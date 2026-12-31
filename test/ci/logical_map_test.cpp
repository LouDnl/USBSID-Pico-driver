/*
 * Logical map test for driver-repo/src, built by test/ci/build.sh.
 * Maps SIDs of made up socket configs, opens no board.
 */

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <libusb.h>

#define private public
#include "USBSID.h"
#include "USBSID_Manager.h"
#undef private

struct Slot { int sid, type, socket; };

struct Layout {
  const char *name;
  uint8_t config[12];         /* READ_SOCKETCFG reply */
  std::vector<Slot> slots;
};

int main(void)
{
  const std::vector<Layout> layouts = {
    {"dual", {0x37, 0x7F, 0x10, 0, 0x31, 0x10, 0, 0x21, 0xF0, 0xF1, 0, 0xFF}, {{0, 3, 1}, {1, 2, 2}}},
    {"dual flipped", {0x37, 0x7F, 0x10, 0, 0x31, 0x10, 0, 0x21, 0xF1, 0xF0, 2, 0xFF}, {{0, 2, 2}, {1, 3, 1}}},
    {"socket two", {0x37, 0x7F, 0x00, 0, 0x11, 0x10, 0, 0x21, 0xFF, 0xF0, 0, 0xFF}, {{0, 2, 2}}},
    {"quad", {0x37, 0x7F, 0x11, 2, 0x32, 0x11, 2, 0x23, 0x10, 0x32, 0, 0xFF}, {{0, 3, 1}, {1, 2, 1}, {2, 2, 2}, {3, 3, 2}}},
    {"quad flipped", {0x37, 0x7F, 0x11, 2, 0x32, 0x11, 2, 0x23, 0x32, 0x10, 2, 0xFF}, {{0, 2, 2}, {1, 3, 2}, {2, 3, 1}, {3, 2, 1}}},
    {"quad mixed", {0x37, 0x7F, 0x11, 2, 0x32, 0x11, 2, 0x23, 0x30, 0x21, 4, 0xFF}, {{0, 3, 1}, {1, 2, 2}, {2, 3, 2}, {3, 2, 1}}},
    {"mirrored", {0x37, 0x7F, 0x10, 0, 0x31, 0x10, 0, 0x21, 0xF0, 0xF1, 1, 0xFF}, {{0, 3, 1}}},
    {"mirrored dual", {0x37, 0x7F, 0x11, 2, 0x32, 0x11, 2, 0x23, 0x10, 0x32, 1, 0xFF}, {{0, 3, 1}, {1, 2, 1}}},
    {"mirrored, flipped ids", {0x37, 0x7F, 0x10, 0, 0x31, 0x10, 0, 0x21, 0xF1, 0xF0, 3, 0xFF}, {{0, 3, 1}}},
    {"no ids", {0x37, 0x7F, 0x10, 0, 0x31, 0x10, 0, 0x21, 0, 0, 0, 0xFF}, {{0, 3, 1}, {1, 2, 2}}},
  };

  int failures = 0;
  for (const Layout &l : layouts) {
    USBSID_Manager m;
    m.devices_.emplace_back(new USBSID_NS::USBSID_Class());
    m.devices_[0]->us_PortIsOpen = true;     /* Socket config parsers need an open port */
    USBSID_Manager::BoardInfo board;
    board.socketconfig_valid = true;
    std::memcpy(board.socketconfig, l.config, sizeof(l.config));
    m.boards_.push_back(board);
    m.BuildLogicalMap();
    m.devices_[0]->us_PortIsOpen = false;

    const std::vector<USBSID_Manager::LogicalSlot> &map = m.LogicalMap();
    bool ok = map.size() == l.slots.size();
    for (size_t i = 0; ok && i < map.size(); i++) {
      ok = map[i].board_index == 0 && map[i].local_slot == l.slots[i].sid
        && map[i].sid_type == l.slots[i].type && map[i].socket == l.slots[i].socket;
    }
    if (!ok) {
      std::printf("FAIL: %s\n", l.name);
      failures++;
    }
  }
  if (failures == 0) std::printf("logical map: all checks passed\n");
  return failures ? 1 : 0;
}
