# HardSID 4U and UPlay

Optional support for HardSID 4U and HardSID UPlay in the C/C++ driver, over USB (libusb 1.0). Off by default.  
`USBSID_Manager` plays on them alongside USBSID-Pico boards, `HardSID_NS::HardSID_Class` drives one device directly.  
Common driver topics are in [CPP_API.md](CPP_API.md).

- [Status](#status)
- [Enable](#enable)
- [Using USBSID_Manager](#using-usbsid_manager)
- [Timing and clock](#timing-and-clock)
- [Reference: HardSID_Class](#reference-hardsid_class)
- [Platforms](#platforms)
- [Silent or stopped device](#silent-or-stopped-device)
- [Tests](#tests)
- [License and credits](#license-and-credits)

# Status

| Part | State |
|---|---|
| HardSID 4U on Linux | Played on a real device |
| HardSID UPlay on Linux | Played on a real device, both sockets |
| macOS, Windows | Not compiled, not tested |

# Enable

1. Define `USBSID_HARDSID` for the whole project. It changes class layout of `USBSID_Manager`: library and every file including its header must agree.
2. Compile `HardSID.cpp` and `HardSID_Stream.cpp` with all other driver sources. Without that define both compile to nothing.

| File in [src](../src) | Content |
|---|---|
| [HardSID.h](../src/HardSID.h), [HardSID.cpp](../src/HardSID.cpp) | `HardSID_Class`: device, queue and device thread |
| [HardSID_Stream.h](../src/HardSID_Stream.h), [HardSID_Stream.cpp](../src/HardSID_Stream.cpp) | `HardSID_Stream`: converts SID writes to USB packages, does no USB |

Requirements are those of the driver: C++11, libusb 1.0 and pthreads.

```shell
g++ -std=c++11 -DUSBSID_HARDSID -I src main.cpp src/*.cpp $(pkg-config --cflags --libs libusb-1.0) -pthread -o myapp
```

CMake, with the target from [CPP_API.md](CPP_API.md#cmake) (it lists both source files):

```cmake
target_compile_definitions(usbsiddrv PUBLIC USBSID_HARDSID)
```

# Using USBSID_Manager

## Device entries

`OpenAll()` opens a HardSID only for an entry in `serials`. An empty list opens USBSID-Pico boards only.

| Entry | SIDs |
|---|---|
| `hardsid:4u` | Sockets 1 to 4 |
| `hardsid:4u:2,3` | Sockets 2 and 3, in that order. A 4U cannot detect empty sockets |
| `hardsid:uplay` | One SID, socket 1 |
| `hardsid:uplay:2` | One SID, socket 2. A relay connects one socket at a time |

- One entry opens one device: list every wanted socket of a 4U in the same entry.
- A second entry for a model opens a second device of that model.
- A malformed entry, or a device that fails to open, is skipped with a message on `stderr`. `OpenAll()` returns `false` when nothing opened.
- `start_threaded` and `with_cycles` apply to USBSID-Pico boards. A HardSID always runs its own thread.
- C interface [USBSIDManagerInterface.h](../src/USBSIDManagerInterface.h) takes the same entries in `openall_USBSIDMgr()`.

## Numbering and addressing

HardSID devices are numbered after all USBSID-Pico boards, whatever their position in `serials`. Among themselves they keep entry order.  
Each chosen socket is one logical SID. `LogicalSlot::local_slot` counts from 0 in entry order.  
As on a USBSID-Pico, `reg` is board local: `local_slot * 0x20` plus SID register. `logical_sid` picks a device, `reg` picks a socket. A write to a block without a socket is dropped, its delay is kept.

With `hardsid:4u:2,3`:

| Logical SID (no USBSID-Pico) | `reg` | Socket |
|---|---|---|
| 0 | `0x00` to `0x18` | 2 |
| 1 | `0x20` to `0x38` | 3 |

## Example

Plays a one second tone on two sockets of a 4U.

```cpp
#include <cstdio>
#include "USBSID_Manager.h"

int main(void)
{
  USBSID_Manager mgr;
  if (!mgr.OpenAll({"hardsid:4u:2,3"})) {
    std::fprintf(stderr, "no HardSID opened\n");
    return 1;
  }
  mgr.SetClockRateAll(985248, false);        // PAL tune

  for (int sid = 0; sid < mgr.TotalSIDs(); sid++) {
    const uint8_t base = (uint8_t)(mgr.LogicalMap()[sid].local_slot * 0x20);
    mgr.WriteRingCycled(sid, base + 0x18, 0x0F, 0);  // volume
    mgr.WriteRingCycled(sid, base + 0x05, 0x09, 0);  // attack, decay
    mgr.WriteRingCycled(sid, base + 0x06, 0xF0, 0);  // sustain, release
    mgr.WriteRingCycled(sid, base + 0x01, 0x1C, 0);  // frequency high
    mgr.WriteRingCycled(sid, base + 0x04, 0x21, 0);  // sawtooth, gate on
  }
  // 50 frames of 19656 cycles, blocks while the queue is full
  for (int frame = 0; frame < 50; frame++) {
    mgr.WriteRingCycled(0, 0x18, 0x0F, 19655);
  }
  mgr.CloseAll();                            // plays the queue, clears all chips
  return 0;
}
```

USBSID-Pico boards used alongside a HardSID have to be listed too:

```cpp
std::vector<std::string> serials;
for (const auto &found : USBSID_Manager::Enumerate()) serials.push_back(found.serial);
serials.push_back("hardsid:4u");
mgr.OpenAll(serials);                        // all USBSID-Pico boards, then a 4U
```

## Calls that behave differently

| Call | On a HardSID |
|---|---|
| `Board(i)` | `nullptr`. C interface: `board_USBSIDMgr()` returns `NULL` |
| `Boards()` | `serial` is the entry, `numsids` counts sockets. `fmoplsid` and `pcbversion` are `-1`, `socketconfig_valid` is `false` |
| `LogicalMap()` | `sid_type` and `socket` are `0` (unknown), chosen sockets are in the device entry |
| `FirmwareVersionInt()`, `GetStereo()` | `-1` |
| `RefreshBoardInfo()` | `false` |
| `WriteRing()` | Cycle value 0: plain writes play 6 or more cycles apart |
| `WriteRingCycled()`, `WriteRingCycledN()` | Block while about two buffers of writes are queued, 120 ms by default |
| `Read()`, `ReadMulti()` | Last written value, the devices have no SID reads. `0` for a block without a socket |
| `ReadCached()` (`USBSID_SID_STREAM`) | `-1` |
| `StreamStartAll()` (`USBSID_SID_STREAM`) | HardSIDs are skipped and not counted |
| `RingFreeBytes()` | `4096` while a write does not block, else `0`. `4096` for a lost device: callers do not wait |
| `FlushBoard()`, `FlushAll()` | Nothing to flush |
| `SetStereoAll()`, `SetBufferSizeAll()`, `ResetRingBufferAll()`, `RestartRingBufferAll()` | No effect |
| `StartAll()`, `ResetAllRegistersAll()` | Zero registers `0x00` to `0x18` behind queued writes. A 4U clears all four sockets, chosen or not. No effect without writes since last clear |
| `MuteAll()`, `UnMuteAll()`, `SetMutedAll()` | Driver holds volume at 0, filter mode bits are kept. Unmute restores volume |
| `SetClockRateAll()` | Sets tune clock for following writes, see [Timing and clock](#timing-and-clock). `suspend_sids` and `force` have no effect |
| `BoardLost()`, `AnyBoardLost()` | `true` after a USB error or when the device stopped playing. Call `CloseAll()` and open again |
| `CloseAll()` | Plays queued writes, clears all chips, releases the device |

# Timing and clock

## Cycle values

| Caller | Value to send |
|---|---|
| `USBSID_Manager` | Same as for a USBSID-Pico: spacing since previous write **minus 1**, 0 stays 0 |
| `HardSID_Class::Write()` | Spacing unchanged |

The manager adds one cycle, which a USBSID-Pico spends on its own. Writes closer than 6 cycles are spread to 6 cycles apart, later delays make up for it.

## Latency

A thread buffers writes before playback starts, 60 ms by default. Set another value with `SetHardSIDBuffer(ms)` before `OpenAll()`, or `Settings::cushion_ms` on `HardSID_Class`. Raise it when playback has gaps.

- Playback starts within about 60 ms after the first write. A caller that keeps real time hears its writes about 60 ms late.
- A USBSID-Pico playing alongside is not synchronized and plays earlier.
- A pause without writes runs the device empty, buffering starts over with the following write.
- A caller clock slightly off device clock drains or fills the buffer. Delays are stretched by at most 1.5 percent to keep it level.

## Following the device clock

A caller can let the device set its pace, delays are not stretched then. `HardSIDLead()` returns milliseconds buffered above the setting, negative below it. Move each frame deadline by a small part of it:

```cpp
double shift_us = manager.HardSIDLead() * 10.0;             // 1 percent per frame
shift_us = std::max(-100.0, std::min(100.0, shift_us));     // at most 0.5 percent of a PAL frame
next_frame += std::chrono::microseconds((int)shift_us);
```

It returns `0` while nothing plays, and when a USBSID-Pico or second HardSID is open too: those have clocks of their own.

## Tune clock

Delays and SIDs of a HardSID run at a fixed 1 MHz. Call `SetClockRateAll()` with tune clock in Hz, default is PAL (985248).

- Delays are rescaled to 1 MHz.
- Voice frequencies are rescaled to keep their pitch, values above `0xFFFF` are clipped.
- Envelope speed cannot be corrected: PAL envelopes run 1.5 percent fast, NTSC 2.2 percent slow.

# Reference: HardSID_Class

Header [HardSID.h](../src/HardSID.h), namespace `HardSID_NS`. One object drives one device. Objects cannot be copied, the destructor calls `Close()`.

```cpp
HardSID_NS::HardSID_Class hs;
HardSID_NS::HardSID_Class::Settings settings;
settings.cushion_ms = 100;
if (!hs.Open(0, settings)) {
  std::fprintf(stderr, "%s\n", hs.Error().c_str());
  return 1;
}
hs.Write(0, 0x18, 0x0F, 0);                  // socket 1 of a 4U
hs.Close();
```

## Settings

| Member | Default | Meaning |
|---|---|---|
| `Model model` | `HS_4U` | `HS_4U` or `HS_UPLAY` |
| `int socket` | `0` | UPlay: socket to play on, `0` or `1`. Unused on a 4U |
| `uint32_t clock_hz` | `HS_PAL_HZ` | Clock of the tune. Also defined: `HS_NTSC_HZ`, `HS_CLOCK_HZ` (1 MHz, no rescaling) |
| `int cushion_ms` | `60` | Writes buffered before playback starts, also the latency. Minimum 20 |
| `double max_stretch` | `0.015` | Limit of tempo correction, `0` disables it |

## Methods

| Method | Description |
|---|---|
| `static int Count(Model model = HS_4U)` | Number of attached devices of a model, opens none |
| `bool Open(int index, const Settings &settings)` | Open the `index`-th device of `settings.model`, clear its chips and verify that it plays. `false` on failure, see `Error()` |
| `bool Open(int index = 0)` | Same with default settings (4U) |
| `void Close(void)` | Play queued writes, clear all chips, release the device |
| `bool IsOpen(void)` | `true` while the device accepts writes, `false` after a USB error or a stall |
| `std::string Error(void)` | First error since `Open()`, empty without one |
| `bool Write(int chip, uint8_t reg, uint8_t val, uint32_t cycles)` | Queue a write. `chip` is `0` to `3` (socket number - 1) on a 4U, `0` on a UPlay. `reg` is `0x00` to `0x18`. `cycles` is the time since previous write. Writes to other chips or registers are dropped, their delay is kept. Blocks while more than two cushions wait to be played, returns `false` for a lost device |
| `bool HasRoom(void)` | `false` when the following `Write()` blocks |
| `uint8_t Read(int chip, uint8_t reg)` | Last written value |
| `double Lead(void)` | Milliseconds buffered above `cushion_ms`, negative below it, smoothed. `0` while nothing plays. See [Following the device clock](#following-the-device-clock) |
| `void Reset(void)` | Clear all chips behind queued writes |
| `void SetMuted(bool muted)` | Hold volume of all chips at 0, unmute restores it |
| `void SetClock(uint32_t clock_hz)` | Clock for following writes. Ignored when not open |
| `Stats GetStats(void)` | Counters, see below |

Call `Open()` and `Close()` from one thread. The other methods lock internally.

## Stats

| Member | Meaning |
|---|---|
| `uint64_t writes` | Writes queued |
| `uint64_t packages` | USB packages of writes sent |
| `uint32_t starts` | Playback starts from an empty device |
| `uint32_t underruns` | Device ran empty while writes were waiting |
| `double buffered_ms` | Smoothed buffer level |
| `double stretch` | Current tempo correction factor |

# Platforms

## Linux

USB ids are `6581:8580` (4U) and `6581:8581` (UPlay). A user needs read and write access to the device. This repository ships no udev rule, an example for `/etc/udev/rules.d/70-hardsid.rules`:

```
SUBSYSTEM=="usb", ATTR{idVendor}=="6581", ATTR{idProduct}=="8580", MODE="0660", GROUP="plugdev", TAG+="uaccess"
SUBSYSTEM=="usb", ATTR{idVendor}=="6581", ATTR{idProduct}=="8581", MODE="0660", GROUP="plugdev", TAG+="uaccess"
```

```shell
sudo udevadm control --reload-rules
sudo udevadm trigger
```

Without access, opening fails with `open: LIBUSB_ERROR_ACCESS`. The driver sets libusb auto-detach for an active kernel driver.

## macOS

Not compiled or tested.  
Claiming a 4U with libusb 1.0.28 or later [panics the kernel](https://github.com/libusb/libusb/issues/1762) before macOS 27.3.1. The driver refuses to open a 4U in that combination. A UPlay has no such guard.

## Windows

Not compiled or tested. libusb needs a compatible driver (WinUSB, libusbK or UsbDk) bound to the device, see [platform notes](CPP_API.md#platform-notes).

# Silent or stopped device

A stopped HardSID can still take data and report play mode, while skipping all delays. A second start command does not revive it.  
**Switch its power off and on, then open again.**

The driver checks for this at open and during playback. Messages (from `Error()`, and on `stderr`):

| Message | Meaning |
|---|---|
| `device stopped`, `play mode does not start` | Device is not in play mode and cannot be started |
| `device does not play`, `device buffer stays full` | Device does not work off its buffer |
| `device skips delays` | Device takes data without playing it in time |
| `open: ...`, `claim: ...` | Not attached, no permission or in use by another program |

No error and still no sound: check socket numbers in the entry (a 4U cannot detect empty sockets) and mute state.

# Tests

[test/hardsid](../test/hardsid) holds tests on a simulated 4U and UPlay: [fake_libusb.cpp](../test/hardsid/fake_libusb.cpp) replaces libusb, no hardware needed.  
`test/ci/build.sh src` builds the driver with `USBSID_HARDSID` as one of its variants and runs `hs_test ci`.

Run single cases from the repository root:

```shell
g++ -std=c++17 -pthread -DUSBSID_HARDSID -I src $(pkg-config --cflags libusb-1.0) \
  test/hardsid/hs_test.cpp test/hardsid/fake_libusb.cpp src/*.cpp -o hs_test
./hs_test          # list cases
./hs_test manager  # exit code 0 when all checks pass
```

`ci` runs `stream`, `open`, `mute`, `manager`, `uplay` and `unplug`. Cases `sparse`, `slow`, `nostretch`, `fast`, `dense`, `pause`, `reset`, `stall` and `pressure` depend on exact timing and are not part of it.

[hs_replay.cpp](../test/hardsid/hs_replay.cpp) plays a recorded write list on a real device (default `hardsid:4u:2,3`):

```shell
g++ -std=c++17 -pthread -DUSBSID_HARDSID -I src test/hardsid/hs_replay.cpp src/*.cpp \
  $(pkg-config --cflags --libs libusb-1.0) -o hs_replay
./hs_replay writes.txt hardsid:4u:1,2
```

Each line of the list is `<seconds> <sid> <register> <value> <cycles>` in decimal: time since start, SID number, SID register, value and cycle value as sent to `WriteRingCycled()`.

# License and credits

HardSID support is part of the driver, GPLv3 or later.  
Protocol: [hardsid4u](https://github.com/pjthulin/hardsid4u) by Jonas Thulin, MIT, see [LICENSE-hardsid4u](../src/LICENSE-hardsid4u).  
Timing measurements: Thomas Jansson, SID Factory II.
