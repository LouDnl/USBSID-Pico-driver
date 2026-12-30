#include "fake_libusb.h"

#include <libusb.h>

#include <algorithm>
#include <chrono>
#include <cstring>
#include <mutex>

struct libusb_context { int unused; };
struct libusb_device { int unused; };
struct libusb_device_handle { int unused; };

Sim sim;
static std::recursive_mutex sim_mutex;
static libusb_context context;
static libusb_device device;
static libusb_device_handle handle;

double SimNow(void)
{
  using namespace std::chrono;
  return duration<double>(steady_clock::now().time_since_epoch()).count();
}

void SimReset(void)
{
  std::lock_guard<std::recursive_mutex> lock(sim_mutex);
  sim = Sim();
}

SimLock::SimLock() { sim_mutex.lock(); }
SimLock::~SimLock() { sim_mutex.unlock(); }

void SimSet(bool & flag)
{
  SimLock hold;
  flag = true;
}

size_t SimPlayed(void)
{
  SimLock hold;
  return sim.played.size();
}

/* Run one package, return its end time */
static double Run(const Sim::Block & block, double start, int & relay, bool & power)
{
  double t = start, due = start;    /* A long delay makes up for slow words before it */
  for (size_t i = 0; i < block.data.size(); i += 2) {
    const int data = block.data[i], command = block.data[i + 1];
    if (command == 0xEE || command == 0xEF) {
      if (!sim.swallow) due += (command == 0xEF ? data << 8 : data) * 1e-6;
      t = std::max(t + 1.3e-6, due);
    } else if (sim.product == 0x8581 && (command == 0xA0 || command == 0xC0)) {
      if (!power) relay = command == 0xC0;
    } else if (sim.product == 0x8581 && command == 0xF0) {
      if (data == 7) power = false;
      if (data == 2) power = true;
    } else if (sim.product == 0x8581) {
      t += 4.6e-6;
      if (power && command >= 0x80 && command < 0xA0) sim.played.push_back({t, relay, command & 0x1F, data});
    } else {
      t += 4.6e-6;
      sim.played.push_back({t, command >> 5, command & 0x1F, data});
    }
  }
  return t;
}

void SimAdvance(void)
{
  std::lock_guard<std::recursive_mutex> lock(sim_mutex);
  const double now = SimNow();
  while (sim.ring.size() > 1) {     /* The last package is held back */
    const double start = std::max(sim.free_at, sim.ring[1].arrival);
    if (start > now) return;
    const size_t before = sim.played.size();
    int relay = sim.relay;
    bool power = sim.power;
    const double end = Run(sim.ring.front(), start, relay, power);
    if (end > now) {
      sim.played.resize(before);
      return;
    }
    if (sim.free_at > 0 && start > sim.free_at + 0.001) sim.gaps.push_back(start - sim.free_at);
    if (sim.free_at > 0) sim.starved += start - sim.free_at;
    sim.free_at = end;
    sim.ring.pop_front();
    sim.relay = relay;
    sim.power = power;
    sim.play = (sim.play + 512) & 0x1FFF;
  }
}

extern "C" {

int LIBUSB_CALL libusb_init(libusb_context ** ctx) { *ctx = &context; return 0; }
void LIBUSB_CALL libusb_exit(libusb_context *) {}
const char * LIBUSB_CALL libusb_error_name(int) { return "simulated error"; }

ssize_t LIBUSB_CALL libusb_get_device_list(libusb_context *, libusb_device *** list)
{
  static libusb_device * devices[2];
  devices[0] = sim.present ? &device : nullptr;
  *list = devices;
  return sim.present ? 1 : 0;
}

void LIBUSB_CALL libusb_free_device_list(libusb_device **, int) {}

int LIBUSB_CALL libusb_get_device_descriptor(libusb_device *, struct libusb_device_descriptor * desc)
{
  std::memset(desc, 0, sizeof(*desc));
  desc->idVendor = 0x6581;
  desc->idProduct = (uint16_t)sim.product;
  return 0;
}

int LIBUSB_CALL libusb_open(libusb_device *, libusb_device_handle ** h) { *h = &handle; return 0; }
void LIBUSB_CALL libusb_close(libusb_device_handle *) { sim.closed++; }
int LIBUSB_CALL libusb_set_auto_detach_kernel_driver(libusb_device_handle *, int) { return 0; }
int LIBUSB_CALL libusb_get_configuration(libusb_device_handle *, int * config) { *config = 1; return 0; }
int LIBUSB_CALL libusb_set_configuration(libusb_device_handle *, int) { return 0; }
int LIBUSB_CALL libusb_claim_interface(libusb_device_handle *, int) { return sim.busy ? LIBUSB_ERROR_BUSY : 0; }
int LIBUSB_CALL libusb_release_interface(libusb_device_handle *, int) { sim.released++; return 0; }

int LIBUSB_CALL libusb_bulk_transfer(libusb_device_handle *, unsigned char ep, unsigned char * data,
                                     int length, int * done, unsigned int)
{
  std::lock_guard<std::recursive_mutex> lock(sim_mutex);
  if (sim.unplugged) return LIBUSB_ERROR_NO_DEVICE;
  SimAdvance();
  *done = length;
  if (ep == 0x81) {
    std::memset(data, 0, length);
    const int fields[3] = {sim.play, sim.fill, sim.mode};
    for (int i = 0; i < 3; i++) {
      data[26 + 2 * i] = (uint8_t)fields[i];
      data[27 + 2 * i] = (uint8_t)(fields[i] >> 8);
    }
    return 0;
  }
  if (length != 512) return LIBUSB_ERROR_INVALID_PARAM;
  if (data[0] == 0xFF && data[1] == 0xFF && data[2] == 0x01 && data[3] == 0x00) {
    sim.starts++;
    sim.mode = sim.mode == 0 ? 0x81 : 0x01;   /* A second start block stops the device */
    return 0;
  }
  Sim::Block block;
  std::memcpy(block.data.data(), data, 512);
  block.arrival = SimNow();
  for (int i = 0; i < 512; i += 2) {
    if (data[i] == 0xFF && data[i + 1] == 0xFF) sim.escapes++;
  }
  sim.ring.push_back(block);
  if (sim.ring.size() > 16) return LIBUSB_ERROR_OVERFLOW;
  sim.fill = (sim.fill + 512) & 0x1FFF;
  return 0;
}

/* Called on macOS only */
const struct libusb_version * LIBUSB_CALL libusb_get_version(void)
{
  static const struct libusb_version older = {1, 0, 27, 0, "", ""}, newer = {1, 0, 28, 0, "", ""};
  return sim.libusb_micro < 28 ? &older : &newer;
}
int LIBUSB_CALL libusb_set_interface_alt_setting(libusb_device_handle *, int, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }

/* Calls of USBSID.cpp, no USBSID-Pico is attached */
struct libusb_transfer * LIBUSB_CALL libusb_alloc_transfer(int) { return nullptr; }
int LIBUSB_CALL libusb_attach_kernel_driver(libusb_device_handle *, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_cancel_transfer(struct libusb_transfer *) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_clear_halt(libusb_device_handle *, unsigned char) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_control_transfer(libusb_device_handle *, uint8_t, uint8_t, uint16_t, uint16_t, unsigned char *, uint16_t, unsigned int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_detach_kernel_driver(libusb_device_handle *, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
unsigned char * LIBUSB_CALL libusb_dev_mem_alloc(libusb_device_handle *, size_t) { return nullptr; }
int LIBUSB_CALL libusb_dev_mem_free(libusb_device_handle *, unsigned char *, size_t) { return LIBUSB_ERROR_NOT_SUPPORTED; }
void LIBUSB_CALL libusb_free_transfer(struct libusb_transfer *) {}
uint8_t LIBUSB_CALL libusb_get_bus_number(libusb_device *) { return 0; }
libusb_device * LIBUSB_CALL libusb_get_device(libusb_device_handle *) { return nullptr; }
int LIBUSB_CALL libusb_get_port_numbers(libusb_device *, uint8_t *, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_get_string_descriptor_ascii(libusb_device_handle *, uint8_t, unsigned char *, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_handle_events_timeout_completed(libusb_context *, struct timeval *, int *) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALL libusb_kernel_driver_active(libusb_device_handle *, int) { return LIBUSB_ERROR_NOT_SUPPORTED; }
int LIBUSB_CALLV libusb_set_option(libusb_context *, enum libusb_option,  ...) { return LIBUSB_ERROR_NOT_SUPPORTED; }
const char * LIBUSB_CALL libusb_strerror(int) { return nullptr; }
int LIBUSB_CALL libusb_submit_transfer(struct libusb_transfer *) { return LIBUSB_ERROR_NOT_SUPPORTED; }

} /* extern "C" */
