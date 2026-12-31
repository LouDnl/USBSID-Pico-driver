/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * HardSID.cpp
 * This file is part of USBSID-Pico-driver (https://github.com/LouDnl/USBSID-Pico-driver)
 * File author: LouD
 *
 * HardSID 4U protocol by Jonas Thulin (hardsid4u, MIT, see LICENSE-hardsid4u),
 * timing measurements by Thomas Jansson (SID Factory II)
 *
 * USBSID-Pico-driver
 * Copyright (C) 2024-2026  LouD
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 *
 */

#ifdef USBSID_HARDSID

#include "HardSID.h"

#include <libusb.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <vector>
#ifdef __APPLE__
#include <sys/sysctl.h>
#endif

using namespace HardSID_NS;


enum {
  EP_OUT            = 0x02,
  EP_IN             = 0x81,
  STATUS_SIZE       = 64,
  RING_SIZE         = 0x2000,
  RING_MIN_FREE     = 0x1000,
  MODE_MASK         = 0x8F,     /* Mode in the low nibble, bit 7 = playing */
  MODE_SIDPLAY      = 0x01,
  MODE_PLAYING      = 0x80 | MODE_SIDPLAY,
  USB_TIMEOUT_MS    = 1000,
  PROBE_PACKAGES    = 3,
  PROBE_CYCLES      = 40000,
};

/* Seconds */
static const double STATUS_SETTLE = 0.010;  /* Status lags behind a transfer */
static const double POLL_EVERY    = 0.010;
static const double PUSH_BELOW    = 0.020;
static const double SKIP_LIMIT    = 0.060;  /* Allowed lead of the device per window */
static const double SKIP_WINDOW   = 1.0;
static const double RING_TIMEOUT  = 2.0;

static const char POWER_CYCLE[] = ", switch the HardSID off and on";

static double Now(void)
{
  using namespace std::chrono;
  return duration<double>(steady_clock::now().time_since_epoch()).count();
}

static void Sleep(double seconds)
{
  std::this_thread::sleep_for(std::chrono::duration<double>(seconds));
}

#ifdef __APPLE__
/* Claiming a 4U with libusb 1.0.28 or later panics the kernel before macOS 27.3.1
 * See https://github.com/libusb/libusb/issues/1762 */
static bool ClaimPanics(void)
{
  if (libusb_get_version()->micro < 28) return false;
  char text[32] = "";
  size_t size = sizeof(text) - 1;
  int v[3] = {0, 0, 0};
  if (sysctlbyname("kern.osproductversion", text, &size, nullptr, 0) != 0) return true;
  std::sscanf(text, "%d.%d.%d", &v[0], &v[1], &v[2]);
  return v[0] * 10000 + v[1] * 100 + v[2] < 270301;
}
#endif

/* Referenced devices, unref each and free the list with libusb_free_device_list(list, 1) */
static std::vector<libusb_device *> Find(libusb_context * ctx, Model model, libusb_device *** list)
{
  const uint16_t product = model == HS_UPLAY ? HS_PRODUCT_UPLAY : HS_PRODUCT_4U;
  std::vector<libusb_device *> found;
  const ssize_t count = libusb_get_device_list(ctx, list);
  for (ssize_t i = 0; i < count; i++) {
    libusb_device_descriptor desc;
    if (libusb_get_device_descriptor((*list)[i], &desc) != 0) continue;
    if (desc.idVendor == HS_VENDOR_ID && desc.idProduct == product) found.push_back((*list)[i]);
  }
  if (count < 0) *list = nullptr;
  return found;
}

int HardSID_Class::Count(Model model)
{
  libusb_context * ctx = nullptr;
  if (libusb_init(&ctx) != 0) return 0;
  libusb_device ** list = nullptr;
  const int count = (int)Find(ctx, model, &list).size();
  if (list) libusb_free_device_list(list, 1);
  libusb_exit(ctx);
  return count;
}

bool HardSID_Class::Open(int index, const Settings & settings)
{
  Close();
  settings_ = settings;
  settings_.cushion_ms = std::max(20, settings_.cushion_ms);
  {
    std::lock_guard<std::mutex> lock(mutex_);
    queue_.clear();
    queued_cycles_ = backlog_cycles_ = 0;
    stop_ = false;
    clean_ = true;
    muted_ = false;
    error_.clear();
    std::memset(shadow_, 0, sizeof(shadow_));
    stats_ = Stats();
  }
  stream_ = HardSID_Stream(settings_.clock_hz, settings_.model);
  inflight_.clear();
  idle_ = true;
  dry_at_ = first_pending_ = last_send_ = last_poll_ = window_start_ = skipped_ = 0;
  last_level_ = 0;
  level_ = settings_.cushion_ms / 1000.0;

  if (!Connect(index) || !StartPlayMode() || !Probe()) {
    Release();
    return false;
  }
  {
    std::lock_guard<std::mutex> lock(mutex_);
    open_ = true;
  }
  thread_ = std::thread(&HardSID_Class::Run, this);
  return true;
}

bool HardSID_Class::Connect(int index)
{
#ifdef __APPLE__
  if (settings_.model == HS_4U && ClaimPanics()) return Fail("libusb 1.0.28 or later needs macOS 27.3.1 for a HardSID 4U");
#endif
  int rc = libusb_init(&ctx_);
  if (rc != 0) {
    ctx_ = nullptr;
    return FailUsb("libusb init", rc);
  }
  libusb_device ** list = nullptr;
  const std::vector<libusb_device *> found = Find(ctx_, settings_.model, &list);
  rc = (index >= 0 && index < (int)found.size()) ? libusb_open(found[index], &handle_) : LIBUSB_ERROR_NO_DEVICE;
  if (list) libusb_free_device_list(list, 1);
  if (rc != 0) {
    handle_ = nullptr;
    return FailUsb("open", rc);
  }
  libusb_set_auto_detach_kernel_driver(handle_, 1);
  int config = 0;
  if (libusb_get_configuration(handle_, &config) != 0 || config != 1) {
    rc = libusb_set_configuration(handle_, 1);
    if (rc != 0) return FailUsb("set configuration", rc);
  }
  rc = libusb_claim_interface(handle_, 0);
  if (rc != 0) return FailUsb("claim", rc);
  claimed_ = true;
  return true;
}

void HardSID_Class::Close(void)
{
  if (!thread_.joinable()) return;
  {
    std::lock_guard<std::mutex> lock(mutex_);
    stop_ = true;
  }
  wake_.notify_all();
  room_.notify_all();
  thread_.join();
  Release();
}

void HardSID_Class::Release(void)
{
  if (handle_) {
    if (claimed_) libusb_release_interface(handle_, 0);
    libusb_close(handle_);
  }
  if (ctx_) libusb_exit(ctx_);
  claimed_ = false;
  handle_ = nullptr;
  ctx_ = nullptr;
}

bool HardSID_Class::IsOpen(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return open_;
}

std::string HardSID_Class::Error(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return error_;
}

double HardSID_Class::Lead(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return open_ ? lead_ms_ : 0;
}

HardSID_Class::Stats HardSID_Class::GetStats(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return stats_;
}

bool HardSID_Class::Write(int chip, uint8_t reg, uint8_t val, uint32_t cycles)
{
  std::unique_lock<std::mutex> lock(mutex_);
  const uint64_t limit = (uint64_t)settings_.cushion_ms * 2 * 1000;
  room_.wait(lock, [&] { return !open_ || stop_ || queued_cycles_ + backlog_cycles_ <= limit; });
  if (!open_ || stop_) return false;
  if (chip < 0 || chip >= HS_CHIPS) {
    chip = HS_CHIPS;                /* The stream keeps the delay and drops the write */
  } else {
    shadow_[chip][reg & 0x1F] = val;
    if (muted_ && reg == HS_LAST_REG) val &= 0xF0;
  }
  queue_.push_back({ITEM_WRITE, (uint8_t)chip, reg, val, cycles});
  queued_cycles_ += std::max<uint32_t>(cycles, HS_WRITE_CYCLES);
  stats_.writes++;
  clean_ = false;
  return true;
}

bool HardSID_Class::HasRoom(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return !open_ || queued_cycles_ + backlog_cycles_ <= (uint64_t)settings_.cushion_ms * 2 * 1000;
}

void HardSID_Class::SetMuted(bool muted)
{
  std::lock_guard<std::mutex> lock(mutex_);
  if (!open_ || muted_ == muted) return;
  muted_ = muted;
  for (uint8_t chip = 0; chip < HS_CHIPS; chip++) {
    const uint8_t val = shadow_[chip][HS_LAST_REG];
    if ((val & 0x0F) == 0) continue;
    queue_.push_back({ITEM_WRITE, chip, HS_LAST_REG, (uint8_t)(muted ? val & 0xF0 : val), 0});
  }
}

uint8_t HardSID_Class::Read(int chip, uint8_t reg)
{
  std::lock_guard<std::mutex> lock(mutex_);
  return (chip >= 0 && chip < HS_CHIPS) ? shadow_[chip][reg & 0x1F] : 0;
}

void HardSID_Class::Reset(void)
{
  std::lock_guard<std::mutex> lock(mutex_);
  if (!open_ || clean_) return;
  std::memset(shadow_, 0, sizeof(shadow_));
  queue_.push_back({ITEM_CLEAR, 0, 0, 0, 0});
  clean_ = true;
}

void HardSID_Class::SetClock(uint32_t clock_hz)
{
  std::lock_guard<std::mutex> lock(mutex_);
  if (open_ && clock_hz) queue_.push_back({ITEM_CLOCK, 0, 0, 0, clock_hz});
}

bool HardSID_Class::Fail(const std::string & text)
{
  {
    std::lock_guard<std::mutex> lock(mutex_);
    if (error_.empty()) error_ = text;
    open_ = false;
    queue_.clear();
    queued_cycles_ = 0;
  }
  room_.notify_all();
  return false;
}

bool HardSID_Class::FailUsb(const char * what, int rc)
{
  return Fail(std::string(what) + ": " + libusb_error_name(rc));
}

/* USB */

bool HardSID_Class::ReadStatus(Status & status)
{
  uint8_t b[STATUS_SIZE];
  int len = 0;
  const int rc = libusb_bulk_transfer(handle_, EP_IN, b, sizeof(b), &len, USB_TIMEOUT_MS);
  if (rc != 0) return FailUsb("read status", rc);
  if (len < 32) return Fail("short status");
  status.play = b[26] | b[27] << 8;
  status.fill = b[28] | b[29] << 8;
  status.mode = b[30] | b[31] << 8;
  return true;
}

int HardSID_Class::PackagesInDevice(void)
{
  Status s;
  if (!ReadStatus(s)) return -1;
  if ((s.mode & MODE_MASK) != MODE_PLAYING) {
    Fail(std::string("device stopped") + POWER_CYCLE);
    return -1;
  }
  return (((s.fill - s.play) & (RING_SIZE - 1)) + HS_PACKAGE_SIZE - 1) / HS_PACKAGE_SIZE;
}

bool HardSID_Class::SendPackage(const Package & package)
{
  int len = 0;
  uint8_t * data = const_cast<uint8_t *>(package.data.data());
  const int rc = libusb_bulk_transfer(handle_, EP_OUT, data, HS_PACKAGE_SIZE, &len, USB_TIMEOUT_MS);
  if (rc != 0) return FailUsb("write", rc);
  return len == HS_PACKAGE_SIZE || Fail("short write");
}

bool HardSID_Class::StartPlayMode(void)
{
  Status s;
  if (!ReadStatus(s)) return false;
  if ((s.mode & MODE_MASK) == MODE_PLAYING) return true;
  /* A second start block does not revive a stopped device */
  if ((s.mode & 0x0F) == MODE_SIDPLAY) return Fail(std::string("device stopped") + POWER_CYCLE);
  Package start = Package();
  start.data[0] = start.data[1] = 0xFF;
  start.data[2] = MODE_SIDPLAY;
  if (!SendPackage(start)) return false;
  const double end = Now() + RING_TIMEOUT;
  while (ReadStatus(s)) {
    if ((s.mode & MODE_MASK) == MODE_PLAYING) return true;
    if (Now() > end) return Fail(std::string("play mode does not start") + POWER_CYCLE);
    Sleep(0.005);
  }
  return false;
}

bool HardSID_Class::WaitPlayed(double timeout)
{
  const double end = Now() + timeout;
  for (;;) {
    const int packages = PackagesInDevice();
    if (packages < 0) return false;
    if (packages <= 1) return true;
    if (Now() > end) return Fail(std::string("device does not play") + POWER_CYCLE);
    Sleep(0.002);
  }
}

/* A stopped device takes data and reports play mode, only its missing delays show it */
bool HardSID_Class::Probe(void)
{
  if (!WaitPlayed(RING_TIMEOUT)) return false;
  HardSID_Stream stream(HS_CLOCK_HZ, settings_.model);
  stream.SelectSocket(settings_.socket);
  stream.Clear(Chips());
  for (int i = 0; i < PROBE_PACKAGES; i++) {
    stream.Write(0, HS_LAST_REG, 0, PROBE_CYCLES);
    stream.Flush();
  }
  const double want = (double)stream.PendingCycles() / HS_CLOCK_HZ;
  const double start = Now();
  while (stream.HasPackage()) {
    if (!SendPackage(stream.TakePackage())) return false;
  }
  if (!SendPackage(HardSID_Stream::Silence())) return false;
  Sleep(STATUS_SETTLE);
  if (!WaitPlayed(RING_TIMEOUT)) return false;
  return Now() - start >= want * 0.5 || Fail(std::string("device skips delays") + POWER_CYCLE);
}

/* Device thread */

void HardSID_Class::Run(void)
{
  bool stopping = false, ok = true;
  std::deque<Item> items;
  while (ok && !stopping) {
    {
      std::unique_lock<std::mutex> lock(mutex_);
      wake_.wait_for(lock, std::chrono::milliseconds(5), [&] { return stop_; });
      stopping = stop_;
      items.swap(queue_);
      backlog_cycles_ += queued_cycles_;
      queued_cycles_ = 0;
    }
    Encode(items);
    items.clear();
    ok = Feed();
    {
      const double left = std::max(0.0, dry_at_ - Now()) * HS_CLOCK_HZ;
      std::lock_guard<std::mutex> lock(mutex_);
      backlog_cycles_ = (uint64_t)left + stream_.PendingCycles() + (inflight_.empty() ? 0 : inflight_.back());
    }
    room_.notify_all();
  }
  if (ok) ok = Finish();
  if (!ok) std::fprintf(stderr, "[HARDSID] %s\n", Error().c_str());
  std::lock_guard<std::mutex> lock(mutex_);
  open_ = false;
}

/* Play what is left and clear all chips */
bool HardSID_Class::Finish(void)
{
  stream_.Clear(Chips());
  stream_.PowerDown();
  stream_.Flush();
  if (!Transmit() || !SendPackage(HardSID_Stream::Silence())) return false;
  Sleep(STATUS_SETTLE);
  return WaitPlayed(RING_TIMEOUT + settings_.cushion_ms * 3 / 1000.0);
}

void HardSID_Class::Encode(const std::deque<Item> & items)
{
  for (const Item & item : items) {
    if (item.type == ITEM_CLOCK) {
      stream_.SetClock(item.arg);
      continue;
    }
    if (first_pending_ == 0) first_pending_ = Now();
    if (item.type == ITEM_CLEAR) stream_.Clear(Chips());
    else stream_.Write(item.chip, item.reg, item.val, item.arg);
  }
}

bool HardSID_Class::Feed(void)
{
  const double cushion = settings_.cushion_ms / 1000.0;
  const double pending = (double)stream_.PendingCycles() / HS_CLOCK_HZ;
  double now = Now();

  if (idle_) {
    if (stream_.Empty()) return true;
    if (pending < cushion && now - first_pending_ < cushion) return true;
    idle_ = false;
    level_ = std::max(pending, cushion);
    last_level_ = now;
    stream_.Flush();
    std::lock_guard<std::mutex> lock(mutex_);
    stats_.starts++;
  } else {
    if (now - last_poll_ >= POLL_EVERY && !Poll()) return false;
    if (dry_at_ - now < cushion / 2) stream_.Flush();
  }
  if (!Transmit()) return false;
  Level();

  /* Release the held package, go idle once it played */
  now = Now();
  if (dry_at_ - now < PUSH_BELOW && stream_.Empty()) {
    if (!inflight_.empty() && inflight_.back() > 0) {
      dry_at_ = std::max(dry_at_, now) + (double)inflight_.back() / HS_CLOCK_HZ;
      if (!SendPackage(HardSID_Stream::Silence())) return false;
      inflight_.push_back(0);
      last_send_ = Now();
    } else if (dry_at_ <= now) {
      idle_ = true;
      std::lock_guard<std::mutex> lock(mutex_);
      lead_ms_ = 0;
    }
  }
  return true;
}

/* Send finished packages, wait for room in the device */
bool HardSID_Class::Transmit(void)
{
  while (stream_.HasPackage()) {
    const double end = Now() + RING_TIMEOUT;
    for (;;) {
      const int packages = PackagesInDevice();
      if (packages < 0) return false;
      if (RING_SIZE - packages * HS_PACKAGE_SIZE >= RING_MIN_FREE) break;
      if (Now() > end) return Fail(std::string("device buffer stays full") + POWER_CYCLE);
      Sleep(0.002);
    }
    const Package package = stream_.TakePackage();
    const double now = Now();
    const bool dry = !inflight_.empty() && inflight_.back() > 0 && now > dry_at_ + 0.002;
    dry_at_ = std::max(dry_at_, now) + (inflight_.empty() ? 0 : (double)inflight_.back() / HS_CLOCK_HZ);
    if (!SendPackage(package)) return false;
    last_send_ = Now();
    inflight_.push_back(package.cycles);
    while (inflight_.size() > (size_t)RING_SIZE / HS_PACKAGE_SIZE) inflight_.pop_front();
    std::lock_guard<std::mutex> lock(mutex_);
    stats_.packages++;
    stats_.underruns += dry;
  }
  if (stream_.Empty()) first_pending_ = 0;
  return true;
}

/* Compare the play cursor with the model */
bool HardSID_Class::Poll(void)
{
  const double now = Now();
  if (now - last_send_ < STATUS_SETTLE) return true;
  last_poll_ = now;
  const int packages = PackagesInDevice();
  if (packages < 0) return false;
  const size_t left = std::max(1, packages);
  while (inflight_.size() > left) inflight_.pop_front();
  if (inflight_.empty()) return true;

  /* The package at the cursor is partly played, the last one is held back */
  uint64_t cycles = 0;
  for (size_t i = 0; i + 1 < inflight_.size(); i++) cycles += inflight_[i];
  const double latest = now + (double)cycles / HS_CLOCK_HZ;
  const double earliest = latest - (inflight_.size() > 1 ? (double)inflight_.front() / HS_CLOCK_HZ : 0);
  if (dry_at_ > latest) {
    skipped_ += dry_at_ - latest;
    dry_at_ = latest;
  } else if (dry_at_ < earliest) {
    dry_at_ = earliest;
  }
  if (skipped_ > SKIP_LIMIT) return Fail(std::string("device skips delays") + POWER_CYCLE);
  if (now - window_start_ >= SKIP_WINDOW) {
    window_start_ = now;
    skipped_ = 0;
  }
  return true;
}

/* Stretch delays to keep the buffer at the cushion */
void HardSID_Class::Level(void)
{
  const double now = Now();
  const double cushion = settings_.cushion_ms / 1000.0;
  const double held = inflight_.empty() ? 0 : (double)inflight_.back() / HS_CLOCK_HZ;
  const double buffered = std::max(0.0, dry_at_ - now) + held + (double)stream_.PendingCycles() / HS_CLOCK_HZ;
  const double weight = std::min(1.0, now - last_level_);
  last_level_ = now;
  level_ += (buffered - level_) * weight;
  const double limit = settings_.max_stretch;
  const double stretch = 1.0 + std::max(-limit, std::min(limit, (cushion - level_) / cushion * limit * 2));
  stream_.SetStretch(stretch);
  std::lock_guard<std::mutex> lock(mutex_);
  stats_.buffered_ms = level_ * 1000;
  lead_ms_ = idle_ ? 0 : (level_ - cushion) * 1000;
  stats_.stretch = stretch;
}

#endif /* USBSID_HARDSID */
