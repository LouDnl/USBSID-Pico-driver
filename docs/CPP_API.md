# C/C++ driver API

Host driver for USBSID-Pico boards over USB (libusb 1.0). Sources are in [src](../src).  
Wire protocol constants live in [usbsid_protocol.h](../src/usbsid_protocol.h), a copy of the firmware header. Never edit it.

- [Layers](#layers)
- [Usage mode A: vendored source](#usage-mode-a-vendored-source)
- [Usage mode B: prebuilt shared library](#usage-mode-b-prebuilt-shared-library)
- [Lifecycle and threading](#lifecycle-and-threading)
- [Cycle timing](#cycle-timing)
- [Error handling](#error-handling)
- [Reference: USBSID_Class](#reference-usbsid_class)
- [Reference: C interface USBSIDInterface.h](#reference-c-interface-usbsidinterfaceh)
- [Reference: USBSID_Manager](#reference-usbsid_manager)
- [Reference: C interface USBSIDManagerInterface.h](#reference-c-interface-usbsidmanagerinterfaceh)
- [Examples](#examples)

# Layers

| Layer | Header | Language | Use when |
|---|---|---|---|
| `USBSID_NS::USBSID_Class` | [USBSID.h](../src/USBSID.h) | C++11 | One board, C++ host. Full API |
| C wrapper | [USBSIDInterface.h](../src/USBSIDInterface.h) | C99, `extern "C"` | One board, C host, or a shared library boundary |
| `USBSID_Manager` | [USBSID_Manager.h](../src/USBSID_Manager.h) | C++11 | Several boards as one SID address range |
| C wrapper | [USBSIDManagerInterface.h](../src/USBSIDManagerInterface.h) | C99, `extern "C"` | Several boards, C host, or a shared library boundary |

`USBSID_Manager` owns one `USBSID_Class` per board. `USBSID_Manager::Board()` and `board_USBSIDMgr()` lend a board for calls that the manager does not wrap.  
Both C wrappers cast an opaque handle to the C++ class. Every call with a `NULL` handle is a safe no-op that returns a failure value (`0`, `-1` or `false`, see reference).

# Usage mode A: vendored source

Copy into your tree:

- `src/*.cpp`
- `src/*.h`, including `usbsid_protocol.h`

Requirements:

- C++11 compiler. CI builds C++11, 14, 17 and 20 with GCC and Clang on Linux, C++17 with Clang on macOS and with GCC and Clang on Windows (MSYS2 UCRT64 and CLANG64).
- libusb 1.0 development files.
- pthreads. `USBSID.h` includes `<pthread.h>`.
- `-fno-exceptions` works. CI builds every target with it (C++11).

MSVC is not supported. Sources include `<pthread.h>` and use GCC/Clang extensions (`__restrict__`, `#pragma GCC`). CI does not build with MSVC.

Compile options (define for every file that includes driver headers):

| Define | Effect |
|---|---|
| `USBSID_SID_STREAM` | Build the SID stream host API. Off by default. Needs firmware built with `ENABLE_SID_STREAM`. Define it for all files that include driver headers |
| `USE_VENDOR_ITF` | Use the vendor interface instead of CDC. Always on for macOS |
| `USBSID_OUT_PACKETS=<n>` | 64 byte packets per threaded OUT transfer. Default 8 on Android, 1 elsewhere. Values above 1 raise throughput on hosts with slow transfer round trips. With a finite transfer timeout (macOS) long write delays can exceed it |
| `USBSID_DEBUG` | Debug output |
| `USBSID_HARDSID` | Adds HardSID 4U and UPlay support to `USBSID_Manager`, for the whole project. See [HARDSID.md](HARDSID.md) |

## Linux

```shell
sudo apt install build-essential pkg-config libusb-1.0-0-dev

# one step
g++ -std=c++17 -I src main.cpp src/*.cpp $(pkg-config --cflags --libs libusb-1.0) -pthread -o myapp

# static library, then link
for f in src/*.cpp; do
  g++ -std=c++17 -fPIC -pthread -I src $(pkg-config --cflags libusb-1.0) -c "$f" -o "$(basename "${f%.cpp}").o"
done
ar rcs libusbsiddrv.a USBSID*.o HardSID*.o
g++ main.cpp libusbsiddrv.a $(pkg-config --cflags --libs libusb-1.0) -pthread -I src -o myapp
```

A C program links with a C++ linker (or adds `-lstdc++`):

```shell
cc -std=c99 -I src -c main.c -o main.o
g++ main.o libusbsiddrv.a $(pkg-config --libs libusb-1.0) -pthread -o myapp
```

## macOS

```shell
brew install libusb pkg-config
clang++ -std=c++17 -I src main.cpp src/*.cpp $(pkg-config --cflags --libs libusb-1.0) -pthread -o myapp
```

## Windows (MSYS2)

Use the UCRT64 or CLANG64 shell.

```shell
pacman -S --needed mingw-w64-ucrt-x86_64-gcc mingw-w64-ucrt-x86_64-libusb mingw-w64-ucrt-x86_64-pkgconf
g++ -std=c++17 -I src main.cpp src/*.cpp $(pkg-config --cflags --libs libusb-1.0) -pthread -o myapp.exe
```

Windows needs a libusb compatible driver (WinUSB, libusbK or UsbDk) bound to the board. The C++ driver has no API to select a driver. See the [driver note](#platform-notes).

## CMake

```cmake
cmake_minimum_required(VERSION 3.10)
project(myapp CXX)

find_package(PkgConfig REQUIRED)
pkg_check_modules(LIBUSB REQUIRED IMPORTED_TARGET libusb-1.0)
find_package(Threads REQUIRED)

add_library(usbsiddrv STATIC
  third_party/usbsid/USBSID.cpp
  third_party/usbsid/USBSIDInterface.cpp
  third_party/usbsid/USBSID_Manager.cpp
  third_party/usbsid/USBSIDManagerInterface.cpp
  third_party/usbsid/HardSID.cpp
  third_party/usbsid/HardSID_Stream.cpp)
target_include_directories(usbsiddrv PUBLIC third_party/usbsid)
target_compile_features(usbsiddrv PUBLIC cxx_std_11)
set_target_properties(usbsiddrv PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(usbsiddrv PUBLIC PkgConfig::LIBUSB Threads::Threads)
# target_compile_definitions(usbsiddrv PUBLIC USBSID_SID_STREAM)
# target_compile_definitions(usbsiddrv PUBLIC USBSID_HARDSID)

add_executable(myapp main.cpp)
target_link_libraries(myapp PRIVATE usbsiddrv)
```

## VICE style autotools

[libusbsiddrv-vice](../libusbsiddrv-vice) holds `Makefile.am` for `vice/src/lib/libusbsiddrv`. It builds `libusbsiddrv.a` from four `.cpp` files and lists headers (incl. `usbsid_protocol.h`) in `noinst_HEADERS`. It adds `-Wno-unused-variable` to the C++ flags. VICE configure compiles C++ with `-fno-exceptions` and falls back to C++11.  
Run `test/ci/sync_vice.sh` to copy `src/*.cpp`, `src/*.h`, `README.md`, `LICENSE` and `LICENSE-hardsid4u` into that directory. Every release also ships a `USBSID-Pico-driver-vice-<version>` archive with the same files. See [NOTICE.md](../libusbsiddrv-vice/NOTICE.md).  
`test/ci/build.sh <src|vice>` builds and tests both trees. No hardware needed.

# Usage mode B: prebuilt shared library

Released from tag `v<x.y.z>` onward. Not available in earlier releases.

Archives, one per platform: `USBSID-Pico-driver-lib-<platform>-<version>.tar.gz` or `.zip`.

| Platform | Library files | Extras |
|---|---|---|
| `linux-x86_64`, `linux-aarch64` | `libusbsiddrv.so` and SONAME symlinks | `include/`, `lib/pkgconfig/usbsiddrv.pc`. libusb is a system dependency |
| `macos-arm64`, `macos-x86_64` | `libusbsiddrv.dylib` | `include/`, `lib/pkgconfig/usbsiddrv.pc`, bundled libusb |
| `windows-x86_64` | `usbsiddrv.dll`, import library `libusbsiddrv.dll.a` | `include/`, bundled libusb |

`include/` holds the driver headers. Check the archive listing for exact file names.

## ABI

The C++ class API (`USBSID.h`, `USBSID_Manager.h`) is not ABI stable across compilers and standard libraries (MSVC vs MinGW, libstdc++ vs libc++, different compiler versions). Std types (`std::string`, `std::vector`) cross that boundary.  
The C interfaces (`USBSIDInterface.h`, `USBSIDManagerInterface.h`) are `extern "C"` and use only C types. Use them as the boundary with a shared library. Use C++ classes only when your code builds with the same compiler and standard library as the library, or vendor source (mode A).

Define `USBSID_SID_STREAM` only if the library was built with it. Header and library must agree.

## Linux

```shell
# pkg-config
export PKG_CONFIG_PATH=/path/to/unpacked/lib/pkgconfig:$PKG_CONFIG_PATH
cc main.c $(pkg-config --cflags --libs usbsiddrv) -o myapp

# manual
cc -I/path/to/unpacked/include main.c -L/path/to/unpacked -lusbsiddrv -o myapp

# run: rpath, or LD_LIBRARY_PATH
cc ... -Wl,-rpath,/path/to/unpacked
LD_LIBRARY_PATH=/path/to/unpacked ./myapp
```

Install system wide: copy the library files to `/usr/local/lib`, headers to `/usr/local/include`, run `sudo ldconfig`.

## macOS

```shell
cc -I/path/to/unpacked/include main.c -L/path/to/unpacked -lusbsiddrv -Wl,-rpath,/path/to/unpacked -o myapp
# or
DYLD_LIBRARY_PATH=/path/to/unpacked ./myapp
```

Keep bundled libusb beside `libusbsiddrv.dylib`. Without an rpath that fits, set `DYLD_LIBRARY_PATH`. If Gatekeeper blocks an unsigned downloaded dylib, remove the quarantine attribute with `xattr -d com.apple.quarantine <file>`.

## Windows

```shell
gcc -I include main.c -L. -lusbsiddrv -o myapp.exe
```

Place `usbsiddrv.dll` and bundled libusb DLL beside `myapp.exe` (or in a directory on `PATH`). Link with `libusbsiddrv.dll.a` (MinGW). An MSVC toolchain can call the DLL through a C interface with `LoadLibrary` and `GetProcAddress`. This path is not tested by the repository.

## CMake imported target

```cmake
add_library(usbsiddrv SHARED IMPORTED)
set_target_properties(usbsiddrv PROPERTIES
  IMPORTED_LOCATION "${USBSID_DIR}/libusbsiddrv.so"   # .dylib on macOS
  # Windows: IMPORTED_LOCATION usbsiddrv.dll, IMPORTED_IMPLIB libusbsiddrv.dll.a
  INTERFACE_INCLUDE_DIRECTORIES "${USBSID_DIR}/include")
target_link_libraries(myapp PRIVATE usbsiddrv)
```

Or use pkg-config:

```cmake
find_package(PkgConfig REQUIRED)
pkg_check_modules(USBSID REQUIRED IMPORTED_TARGET usbsid)
target_link_libraries(myapp PRIVATE PkgConfig::USBSID)
```

## Platform notes

- Linux: a user needs read/write access to the USB device (VID `0xCAFE`, PID `0x4011`), normally through a udev rule. This repository ships none. See the USBSID-Pico firmware repository for setup details. Without access `USBSID_Init()` returns `-1`.
- Linux and macOS: opening detaches a kernel driver (CDC) if one is active. The driver sets libusb auto-detach: libusb reattaches it on release.
- macOS: driver uses the vendor interface (`USE_VENDOR_ITF`) and a 1000 ms libusb transfer timeout.
- Windows: libusb needs a libusb compatible driver on the board interface (WinUSB, libusbK or UsbDk). The C/C++ driver has no API that picks a driver. Install it with a tool such as Zadig. The Java driver has `setdriver_USBSID()`, see [JAVA_API.md](JAVA_API.md).

# Lifecycle and threading

```
construct  ->  [target + options]  ->  Init  ->  use  ->  Close  ->  destroy
```

1. Construct `USBSID_Class` (or `create_USBSID()`).
2. Optional, before `USBSID_Init()`: `USBSID_SetTargetSerial()`, `USBSID_SetTargetIndex()`, `USBSID_SetPassive()`, `USBSID_SetBufferSize()`, `USBSID_SetDiffSize()`.
3. `USBSID_Init(start_threaded, with_cycles)`. Returns `>= 0` on success, `-1` on failure (no board, access denied, thread start failed). Unless passive, init mutes, clears the bus, unmutes and reads clock rate.
4. Use the API for your chosen mode.
5. `USBSID_Close()`. The destructor closes an open port.

After `USBSID_Close()` an instance does not initialise again: `USBSID_Init()` returns `-1`. Construct a new instance (or `create_USBSID()` again) to reopen. A second `USBSID_Init()` on an open instance returns `0` and changes nothing.

## Modes

| `start_threaded` | `with_cycles` | Write calls that work | Notes |
|---|---|---|---|
| `true` | `true` | `USBSID_WriteRingCycled()`, `USBSID_WriteRingCycledN()` | Ring buffer + driver thread. Cycled writes. Recommended for players and emulators |
| `true` | `false` | `USBSID_WriteRing()` | Ring buffer + driver thread. Plain writes, firmware adds 10 delay cycles to each |
| `false` | any | `USBSID_Write()` overloads, `USBSID_WriteCycled()` | Synchronous. Each call waits for its USB transfer |

A call that does not fit the mode prints `[USBSID] Function '...' cannot be used ...` to stderr and does nothing:

- `USBSID_Write*()` and `USBSID_WriteCycled()`: threaded mode refuses them.
- `USBSID_Read()` (all three overloads): threaded mode refuses it and returns `0xFF`.
- `USBSID_WriteRing()`: needs threaded and not cycled. `USBSID_WriteRingCycled()` and `USBSID_WriteRingCycledN()`: need threaded and cycled.

Reads in threaded mode: use `USBSID_SingleRead()`, `USBSID_ReadTimeout()` or `USBSID_ReadMulti()`. They bypass the ring buffer. Ordering against queued writes is undefined. Call `USBSID_Flush()` first and let the thread send, or pause writes.

## Driver thread and ring buffer

- One driver thread per instance (pthread, joinable). Producers call `USBSID_WriteRing*()` from any thread. A mutex guards the ring, a condition variable wakes that thread.
- The ring holds bytes. A cycled write takes 4 bytes (`reg`, `val`, cycles high, cycles low), a plain write 2 bytes. Default size 8192, minimum 256 (`USBSID_SetBufferSize()`). Minimum distance between head and tail before the thread sends: default 64, minimum 16 (`USBSID_SetDiffSize()`). Set both before `USBSID_Init()`.
- The ring has no overflow protection. Writing faster than the thread sends overwrites unsent data. Use `USBSID_RingFree()` for backpressure. It reads without the lock: treat it as an estimate. One slot stays unused.
- `USBSID_Flush()` (same as `USBSID_SetFlush()`) raises a flag. The driver thread sends everything waiting, in packets of up to 15 cycled writes or 31 plain writes.
- `USBSID_EnableThread()` starts the thread on a running instance, in cycled ring mode. `USBSID_DisableThread()` stops it and switches to non threaded, cycled mode. `USBSID_RestartThread(with_cycles)` stops and starts it again.
- `USBSID_ResetRingBuffer()` and `USBSID_RestartRingBuffer()` drop queued data.
- Request/reply pairs (config queries) serialise on an internal command mutex.
- Callbacks (stream callback) run in a library thread. Do not call USB functions of the same instance from inside them.

## Multiple threads

One `USBSID_Class` instance:

- `USBSID_WriteRing*()` may run on any one producer thread (or several, the ring is locked).
- Config and read calls (`USBSID_Query*`, `USBSID_ReadConfig()` and similar) serialise on an internal mutex.
- Do not close an instance while another thread calls into it.

Separate instances (one per board) are independent.

# Cycle timing

A cycled write carries a delay value. The board spends **delay + 1** PHI2 cycles on it, write cycle included.

| Host path | Value to send |
|---|---|
| USB (CDC or vendor interface), any driver or own protocol code | spacing since previous write **minus 1**, 0 stays 0 |
| Network SID Device (NSD) | spacing unchanged, firmware subtracts: **do not** subtract in host |

Driver code sends values as given. Subtract in emulator or player code:

```c
delay = (spacing > 0) ? (spacing - 1) : 0;
```

Without this every write plays one cycle late. With matching board clock and continuous writes the lag keeps growing, digi tunes can click or skip.

The cycles argument is 16 bit (`uint16_t`). Split longer gaps into several writes (for example a write to a harmless register).  
`USBSID_Write(reg, val, cycles)` and `USBSID_Write(buff, len, cycles)` differ: they wait on the host for `cycles` cycles (busy wait in `USBSID_WaitForCycle()`), then send a plain write. `USBSID_WriteCycled()` sends cycles to the board.

# Error handling

- Failures print to stderr with the `[USBSID]` prefix. Define `USBSID_DEBUG` for verbose output.
- Most `void` calls do nothing when the port is not open and report nothing.
- Return values: `USBSID_Init()` `-1`; config queries `-1` or `NULL`; `USBSID_Read()` returns `0` when not open and `0xFF` when refused or a transfer failed; `USBSID_SingleRead()` returns `0` on timeout or failure.
- Query replies have bounded waits: 500 ms (config queries), 10 s (detect, clone set), 30 s (clone sync).
- `USBSID_IsDeviceLost()` (`devicelost_USBSID()`, `BoardLost()`) turns `true` after an unplug or after 3 failed OUT transfers in a row. Close and open again (new instance) to recover. Poll it from the producer loop.
- `USBSID_Manager::OpenAll()` returns `false` when no board opened. It skips serials that are not attached and boards that fail to open (permissions, unplugged).
- Calls on a `NULL` C handle are safe and return a failure value.

# Reference: USBSID_Class

Namespace `USBSID_NS`, header `USBSID.h`. Functions are members of `USBSID_Class`, apart from `USBSID_EnumerateDevices()`.

## Init, open, close, state

| Function | Description |
|---|---|
| `USBSID_Class()` / `~USBSID_Class()` | Construct. The destructor closes an open port |
| `int USBSID_Init(bool start_threaded, bool with_cycles)` | Open the board, see [Lifecycle](#lifecycle-and-threading). `>= 0` ok, `-1` failure, `0` if already open |
| `int USBSID_Close(void)` | Close. Returns `0`. The instance cannot init again |
| `void USBSID_SetTargetSerial(const std::string &serial)` | Select board by serial. Call before init. Empty string clears |
| `void USBSID_SetTargetIndex(int idx)` | Select board by VID/PID match index (libusb list order), used without serial. Call before init. Default `0` |
| `const std::string& USBSID_GetSerial(void) const` | Serial of the opened board, empty before open or when unreadable |
| `void USBSID_SetPassive(bool on)` | Before init: skip mute, bus clear and clock query on open. Use with the command channel and thread disabled |
| `int USBSID_GetInstanceID(void)` | Instance counter value (diagnostics) |
| `bool USBSID_isInitialised(void)` | `true` after construction, `false` after close |
| `bool USBSID_isAvailable(void)` | Availability flag |
| `bool USBSID_isOpen(void)` | Port is open |
| `bool USBSID_IsDeviceLost(void)` | Unplugged or no longer accepting writes. Close and open again |

## Enumeration

| Function | Description |
|---|---|
| `std::vector<USBSID_DeviceInfo> USBSID_EnumerateDevices(void)` | Free function. List attached boards by VID/PID, none stay open. Each opens briefly to read its serial. Sorted by bus then port path (raw libusb order differs per platform) |

```cpp
struct USBSID_DeviceInfo {
  std::string serial;
  uint8_t bus;
  std::vector<uint8_t> port_path;  // libusb_get_port_numbers()
};
```

Match order: serial target wins over index target.

## SID and board control

| Function | Description |
|---|---|
| `void USBSID_Pause(void)` | Pause playing by releasing chip select pins |
| `void USBSID_Reset(void)` | Reset all SID chips. Sets the flush flag and syncs time |
| `void USBSID_ResetAllRegisters(void)` | Reset registers of all SID chips |
| `void USBSID_Mute(void)` / `USBSID_UnMute(void)` | Mute or unmute all SIDs |
| `void USBSID_SetMuted(bool muted)` | Mute or unmute and set the firmware muted state. Volume writes stay masked while muted |
| `void USBSID_DisableSID(void)` | Release reset pin and unmute |
| `void USBSID_EnableSID(void)` | Assert reset pin and release chip select pins |
| `void USBSID_ClearBus(void)` | Clear the SID bus |
| `void USBSID_SetClockRate(long hz, bool suspend_sids)` | Set CPU clock. `hz` is one of `DEFAULT` 1000000, `PAL` 985248, `NTSC` 1022727, `DREAN` 1023440, `NTSC2` 1022730. `suspend_sids` asserts SID RES while changing (advised). Sends only when the board rate differs |
| `void USBSID_SetClockRate(long hz, bool suspend_sids, bool force)` | `force` sends also when the board runs at this rate |
| `long USBSID_GetClockRate(void)` | CPU clock in Hz, `0` when not open |
| `long USBSID_GetRefreshRate(void)` | Cycles per refresh for the clock set |
| `long USBSID_GetRasterRate(void)` | Cycles per raster for the clock set |
| `void USBSID_SetStereo(int state)` | Mono or stereo. PCB v1.3 and newer |
| `void USBSID_ToggleStereo(void)` | Toggle mono and stereo |
| `int USBSID_GetStereo(void)` | `1` stereo, `0` mono, `-1` on failure or PCB below v1.3 |
| `int USBSID_GetAudioLock(void)` | `1` locked, `0` unlocked, `-1` on failure |
| `int USBSID_SetStereoSave(int state, bool save)` | Set with save flag. Returns state read back, `-1` on failure |
| `int USBSID_LockAudio(bool lock, bool save)` | Lock the audio switch. Bytes sent or `-1` |

## Board info and config

| Function | Description |
|---|---|
| `uint8_t* USBSID_GetSocketConfig(uint8_t socket_config[])` | Raw socket config (`SOCKET_BUFFER_SIZE`, 12 bytes). Real data on the first call per open only, `NULL` otherwise or on failure. Use `USBSID_RefreshSocketConfig()` for repeat reads |
| `int USBSID_RefreshSocketConfig(uint8_t socket_config[])` | Re-read on every call, refreshes cached SID counts. `12` or `-1` |
| `int USBSID_ReadFullConfig(uint8_t config[64])` | Raw `READ_CONFIG` reply, markers checked. `64` or `-1` |
| `int USBSID_GetSocketNumSIDS(int socket, uint8_t cfg[])` | SIDs configured on a socket |
| `int USBSID_GetSocketChipType(int socket, uint8_t cfg[])` | Chip type of a socket, name from `USBSID_ChipTypeName()` |
| `int USBSID_GetSocketSIDType1(int socket, uint8_t cfg[])` | Type of SID 1 of a socket, name from `USBSID_SIDTypeName()` |
| `int USBSID_GetSocketSIDType2(int socket, uint8_t cfg[])` | Type of SID 2 of a socket (clone chip types only), name from `USBSID_SIDTypeName()` |
| `static const char* USBSID_ChipTypeName(int chip_type)` | Display name of a chip type, e.g. `"TESID"`. `"Unknown"` out of range |
| `static const char* USBSID_SIDTypeName(int sid_type)` | Display name of a SID type: `"N/A"`, `"8580"`, `"6581"` or `"FMOpl"`. `"Unknown"` for `0` and out of range |
| `int USBSID_GetNumSIDs(void)` | Total SIDs configured, `0` when not open |
| `int USBSID_GetFMOplSID(void)` | SID number that addresses FMOpl, if configured |
| `int USBSID_GetPCBVersion(void)` | PCB version integer (15 = v1.5), cached, `0` on failure |
| `int USBSID_GetPCBVersionString(char *buff, size_t len)` | e.g. `"1.5"`, NUL terminated. String length or `-1` |
| `int USBSID_GetFirmwareVersionString(char *buff, size_t len)` | e.g. `"0.9.0"`, NUL terminated. String length or `-1` |
| `int USBSID_GetFeatures(void)` | `US_FEATURES` bitmask (`USBSID_FEATURE_*` in `usbsid_protocol.h`), cached. `-1` on failure |
| `int USBSID_GetFirmwareVersionInt(void)` | Firmware version integer (81 = 0.8.1, 100 = 1.0.0), cached. `-1` on failure |

## Clone chip

| Function | Description |
|---|---|
| `int USBSID_CloneSetSidType(int socket, int sid, uint8_t type, uint8_t variant, USBSID_CloneResult *out)` | Set SID type of a clone chip SID. `socket` and `sid` are 1 or 2, `type` is `SIDType` (2 = 8580, 3 = 6581, 4 = FMOpl). `0` when a reply arrived (check `out->status`, `CLONE_OK`), else `-1`. Waits up to 10 s |
| `int USBSID_CloneSync(uint8_t socket_mask, uint8_t out[USBSID_CLONE_REPLY_LEN])` | Push SID types to clone chips. Mask bit 0 and 1 select socket 1 and 2, `0` = both. `out` gets one `CloneStatus` per SID (`0xFF` = not selected). `0` or `-1`. Waits up to 30 s |
| `int USBSID_CloneGetCaps(int socket, int sid, USBSID_CloneCaps *out)` | Capabilities. `0` when a reply arrived (check `out->status`), else `-1` |

## Synchronous direct (any mode)

| Function | Description |
|---|---|
| `void USBSID_SingleWrite(unsigned char *buff, size_t len)` | Write a raw buffer, e.g. a config packet. Blocking bulk transfer |
| `unsigned char USBSID_SingleRead(uint8_t reg)` | Read one register. `0` on timeout or failure. Blocking |
| `int USBSID_ReadTimeout(uint8_t reg, uint8_t *value, unsigned timeout_ms)` | Bounded reply wait. `0` on reply, `-1` on failure (`*value` untouched). Bypasses the ring buffer |
| `int USBSID_ReadMulti(const uint8_t *regs, uint8_t *out, int n)` | Read `n` (1 to 63) registers in one round trip. Returns `n` or `-1`. Firmware below 0.8.1 gets single reads |
| `unsigned char USBSID_SingleReadConfig(unsigned char *buff, size_t len)` | Read `len` config bytes into `buff` |
| `int USBSID_ReadConfig(unsigned char *buff, size_t len)` | Read `len` config bytes. Returns the size read |

## Command channel (use with thread disabled)

| Function | Description |
|---|---|
| `int USBSID_SendCommand(const unsigned char *buff, size_t len)` | Send raw command bytes. Bytes sent or `-1` |
| `int USBSID_ReadResponse(unsigned char *buff, size_t len)` | Read up to `len` reply bytes. Bytes read or `-1` |
| `int USBSID_Xfer(const uint8_t *out, int out_len, uint8_t *in, int in_len, int timeout_ms)` | Drain stale IN data, send `out`, read `in_len` reply bytes. Bytes read, `-2` send failed, `-1` bad arguments, failed reply or timeout |
| `int USBSID_Recv(uint8_t *in, int in_len, int timeout_ms)` | Read `in_len` reply bytes. A late reply is kept on timeout. Bytes read or `-1` |
| `int USBSID_SendConfig(uint8_t sub, uint8_t a, uint8_t b, uint8_t c, uint8_t d)` | Send `(COMMAND << 6 | CONFIG)`, `sub`, `a`..`d` as a 6 byte packet. Bytes sent or `-1` |

## Onboard emulator (firmware with `ONBOARD_EMULATOR=1`)

| Function | Description |
|---|---|
| `int USBSID_UploadTune(const uint8_t *data, size_t len, uint8_t filetype)` | Upload a SID or PRG file. `filetype`: `UPLOAD_FILE_SID`, `UPLOAD_FILE_PRG`. Bytes sent or `-1` |
| `int USBSID_PlayerSetPlaytime(uint32_t ms)` | Max play time of the uploaded tune |
| `int USBSID_PlayerLoad(uint8_t subtune)` | Load and start at a 0 based subtune |
| `int USBSID_PlayerCommand(uint8_t cmd)` | `SID_PLAYER_START`, `_STOP`, `_PAUSE`, `_NEXT`, `_PREV`, `_TWO` |
| `int USBSID_PlayerMute(uint8_t chip, uint8_t voice, bool mute)` | `chip` 0 = all, `voice` 0 = all voices |
| `long USBSID_PlayerTime(void)` | Play time in ms, `-1` on failure |
| `int USBSID_PlayerFfwd(bool on)` | Fast forward on or off |
| `bool USBSID_PlayerMuted(uint8_t state[5])` | Chip mask, then voice masks of chips 1 to 4 |

## Asynchronous direct (non threaded mode)

| Function | Description |
|---|---|
| `void USBSID_Write(unsigned char *buff, size_t len)` | Write a raw buffer. Waits for the transfer |
| `void USBSID_Write(uint8_t reg, uint8_t val)` | Write one register |
| `void USBSID_Write(unsigned char *buff, size_t len, uint16_t cycles)` | Wait `cycles` on the host, then write a buffer |
| `void USBSID_Write(uint8_t reg, uint8_t val, uint16_t cycles)` | Wait `cycles` on the host, then write |
| `void USBSID_WriteCycled(uint8_t reg, uint8_t val, uint16_t cycles)` | Cycled write: board applies the delay. See [Cycle timing](#cycle-timing) |
| `unsigned char USBSID_Read(uint8_t reg)` | Read a register. Not allowed threaded (returns `0xFF`) |
| `unsigned char USBSID_Read(unsigned char *writebuff)` | Send a buffer, return the result |
| `unsigned char USBSID_Read(unsigned char *writebuff, uint16_t cycles)` | Wait `cycles`, send a buffer, return the result |

## Asynchronous thread (threaded mode)

| Function | Description |
|---|---|
| `void USBSID_WriteRing(uint8_t reg, uint8_t val)` | Queue a plain write. Needs `with_cycles == false`. Firmware adds 10 delay cycles |
| `void USBSID_WriteRingCycled(uint8_t reg, uint8_t val, uint16_t cycles)` | Queue a cycled write. Needs `with_cycles == true` |
| `void USBSID_WriteRingCycledN(const uint8_t *items, int count)` | Queue `count` writes of 4 bytes `(reg, val, cycles hi, cycles lo)` with one lock and one wakeup |

Neither call blocks on USB. Both can overwrite unsent data when the ring is full, see `USBSID_RingFree()`.

## Threading and ring buffer control

| Function | Description |
|---|---|
| `void USBSID_EnableThread(void)` | Start the thread (cycled ring mode) if not running |
| `void USBSID_DisableThread(void)` | Stop the thread, switch to non threaded and cycled |
| `void USBSID_RestartThread(bool with_cycles)` | Restart the thread. `true` cycled, `false` plain |
| `void USBSID_SetFlush(void)` / `USBSID_Flush(void)` | Raise the flush flag. Only the driver thread sends |
| `void USBSID_SetBufferSize(int size)` | Ring size in bytes, minimum 256. Before init |
| `void USBSID_SetDiffSize(int size)` | Minimum head/tail distance, minimum 16. Before init |
| `void USBSID_ResetRingBuffer(void)` | Reset the ring to its default state, dropping queued data |
| `void USBSID_RestartRingBuffer(void)` | Free and allocate the ring again, same sizes |
| `int USBSID_RingFree(void)` | Free bytes, unlocked estimate. `0` without a ring |

## Timing

| Function | Description |
|---|---|
| `uint_fast64_t USBSID_WaitForCycle(uint_fast16_t cycles)` | Busy wait for `cycles` cycles. Returns waited nanoseconds |
| `void USBSID_SyncTime(void)` | Reset reference time for cycle delays |

## SID stream (`-DUSBSID_SID_STREAM`)

Needs firmware with `USBSID_FEATURE_SIDSTREAM` (USB interface 7). Works threaded and unthreaded.

| Function | Description |
|---|---|
| `int USBSID_StreamStart(int rate_hz, uint8_t sid_mask)` | Start the stream. Rate 0 = 50 Hz (C wrapper lists 50, 60, 250, 500, 1000). `sid_mask` 0 = all. `0` or `-1` |
| `int USBSID_StreamStop(void)` | Stop and release the interface. Returns `0` |
| `bool USBSID_StreamRunning(void)` | Started and IN transfers alive |
| `int USBSID_StreamQuery(uint8_t info[STREAM_INFO_LEN])` | Raw info reply. `0` or `-1` |
| `int USBSID_ReadCached(uint8_t reg)` | Last streamed value (0 to 255), `-1` when no data for that SID. No USB traffic |
| `int USBSID_GetSidMemory(uint8_t out[128])` | Copy 4 x 32 registers. Mask of SIDs with data, or `-1` |
| `bool USBSID_GetStreamState(int sid, USBSID_StreamState *state)` | Latest frame info of SID 0 to 3 |
| `unsigned int USBSID_StreamErrors(void)` | Failed stream IN transfers |
| `void USBSID_SetStreamCallback(USBSID_StreamCallback cb, void *user)` | Raw frames. `NULL` removes. Runs in the stream event thread: no USB I/O on this instance from inside |

## Public types

```cpp
struct USBSID_CloneResult { uint8_t status, type, variant, persisted; };
struct USBSID_CloneCaps   { uint8_t chip_type, sid_types, variants_8580, variants_6581,
                                    persistence, flags, status, variants_fmopl; };
// stream: USBSID_StreamState { frames, tick, flags, cycles, processed }
```

`sid_types` mask: `0x04` 8580, `0x08` 6581, `0x10` FMOpl. Variant masks: bit 0 is chip default. Constants (`CloneStatus`, `SIDType`, `CLONE_*`, `SID_PLAYER_*`, `UPLOAD_FILE_*`) come from `usbsid_protocol.h` and live in `USBSID_NS`.

# Reference: C interface USBSIDInterface.h

All calls take a `USBSIDitf` handle (`void *`) as first argument unless noted. Header is `extern "C"`. Protocol macros come with it (`USBSID_FEATURE_*`, `USBSID_CFG_IDX_*`, `USBSID_CONFIG_LEN`, `USBSID_SOCKETCONFIG_LEN`, `USBSID_PLAYER_*`, `USBSID_UPLOAD_FILE_*`, `USBSID_CLONE_REPLY_LEN`, `USBSID_FW_VERSION_BATCH_READ`, with `USBSID_SID_STREAM`: `USBSID_STREAM_*`). Buffer size macros: `USBSID_SERIAL_LEN` (64), `USBSID_PORTPATH_LEN` (8).

Each function maps to a C++ member of the same purpose. Semantics, return values and thread behavior are the C++ ones.

| C function | C++ member |
|---|---|
| `USBSIDitf create_USBSID(void)` | construct, `NULL` on allocation failure |
| `int init_USBSID(itf, bool start_threaded, bool with_cycles)` | `USBSID_Init` (`-1` for `NULL`) |
| `void close_USBSID(itf)` | `USBSID_Close` and free the handle. Do not use the handle again |
| `int enumerate_USBSID(USBSIDdevinfo *out, int max)` | `USBSID_EnumerateDevices`. No handle. Returns boards found (may exceed `max`) or `-1`. `out` may be `NULL` when `max` is 0 |
| `settargetserial_USBSID(itf, const char *serial)` | `USBSID_SetTargetSerial`. `NULL` or `""` clears |
| `settargetindex_USBSID(itf, int idx)` | `USBSID_SetTargetIndex` |
| `int getserial_USBSID(itf, char *buff, size_t len)` | `USBSID_GetSerial`. Copies NUL terminated, returns full length or `-1` on bad arguments |
| `setpassive_USBSID(itf, bool)` | `USBSID_SetPassive` |
| `initialised_USBSID`, `available_USBSID`, `portisopen_USBSID`, `devicelost_USBSID` | state getters |
| `pause_USBSID`, `reset_USBSID`, `resetallregisters_USBSID`, `clearbus_USBSID` | `USBSID_Pause`, `_Reset`, `_ResetAllRegisters`, `_ClearBus` |
| `mute_USBSID`, `unmute_USBSID`, `setmuted_USBSID(itf, bool)` | `USBSID_Mute`, `_UnMute`, `_SetMuted` |
| `enablesid_USBSID`, `disablesid_USBSID` | `USBSID_EnableSID`, `_DisableSID` |
| `setclockrate_USBSID(itf, long, bool suspend)` / `setclockrateforced_USBSID(itf, long, bool, bool force)` | `USBSID_SetClockRate` |
| `getclockrate_USBSID`, `getrefreshrate_USBSID`, `getrasterrate_USBSID` | rate getters (`0` for `NULL`) |
| `getnumsids_USBSID`, `getfmoplsid_USBSID`, `getpcbversion_USBSID` | board info |
| `getpcbversionstring_USBSID`, `getfirmwareversionstring_USBSID` (`itf, char *buff, size_t len`) | version strings, length or `-1` |
| `getfeatures_USBSID`, `getfirmwareversionint_USBSID` | cached, `-1` on failure |
| `setstereo_USBSID`, `togglestereo_USBSID`, `getstereo_USBSID`, `getaudiolock_USBSID`, `setstereosave_USBSID`, `lockaudio_USBSID` | audio switch |
| `readfullconfig_USBSID(itf, uint8_t *cfg)` | `USBSID_ReadFullConfig`, buffer `USBSID_CONFIG_LEN`, `64` or `-1` |
| `refreshsocketconfig_USBSID(itf, uint8_t *cfg)` | `USBSID_RefreshSocketConfig`, buffer `USBSID_SOCKETCONFIG_LEN`, `12` or `-1` |
| `bool getsocketconfig_USBSID(itf, uint8_t *cfg)` | `USBSID_GetSocketConfig`. Succeeds once per open |
| `getsocketnumsids_USBSID`, `getsocketchiptype_USBSID`, `getsocketsidtype1_USBSID`, `getsocketsidtype2_USBSID` (`itf, int socket, uint8_t *cfg`) | socket config parsers |
| `const char *chiptypename_USBSID(int chip_type)` | `USBSID_ChipTypeName`, needs no handle |
| `const char *sidtypename_USBSID(int sid_type)` | `USBSID_SIDTypeName`, needs no handle |
| `cloneset_USBSID(itf, socket, sid, type, variant, USBSIDcloneresult *out)` | `USBSID_CloneSetSidType`, waits up to 10 s |
| `clonesync_USBSID(itf, uint8_t socket_mask, uint8_t *out)` | `USBSID_CloneSync`, `out` holds `USBSID_CLONE_REPLY_LEN` bytes, waits up to 30 s |
| `clonecaps_USBSID(itf, socket, sid, USBSIDclonecaps *out)` | `USBSID_CloneGetCaps` |
| `writesingle_USBSID(itf, buff, len)`, `readsingle_USBSID(itf, reg)` | `USBSID_SingleWrite`, `_SingleRead` |
| `readmulti_USBSID(itf, const uint8_t *regs, uint8_t *out, int n)` | `USBSID_ReadMulti` |
| `readtimeout_USBSID(itf, reg, uint8_t *value, unsigned timeout_ms)` | `USBSID_ReadTimeout` |
| `sendcommand_USBSID`, `readresponse_USBSID`, `sendconfig_USBSID(itf, sub, a, b, c, d)` | command channel |
| `xfer_USBSID(itf, out, size_t out_len, in, size_t in_len, unsigned timeout_ms)`, `recv_USBSID(itf, in, size_t in_len, unsigned timeout_ms)` | `USBSID_Xfer`, `_Recv`. `USBSID_HAVE_XFER` is defined `1` |
| `uploadtune_USBSID`, `playersetplaytime_USBSID`, `playerload_USBSID`, `playercommand_USBSID`, `playermute_USBSID`, `playertime_USBSID`, `playermuted_USBSID`, `playerffwd_USBSID` | onboard emulator |
| `writebuffer_USBSID(itf, buff, len)`, `write_USBSID(itf, reg, val)`, `writecycled_USBSID(itf, reg, val, cycles)`, `read_USBSID(itf, reg)` | non threaded writes and read |
| `writering_USBSID`, `writeringcycled_USBSID`, `writeringcycledn_USBSID(itf, const uint8_t *items, int count)` | ring writes |
| `enablethread_USBSID`, `disablethread_USBSID`, `restartthread_USBSID(itf, bool with_cycles)` | thread control |
| `setflush_USBSID`, `flush_USBSID`, `resetringbuffer_USBSID`, `restartringbuffer_USBSID`, `ringfree_USBSID`, `setbuffsize_USBSID`, `setdiffsize_USBSID` | ring control. `ringfree_USBSID` counts 4 bytes per cycled write |
| `int_fast64_t waitforcycle_USBSID(itf, uint_fast64_t cycles)` | `USBSID_WaitForCycle`, splits into 16 bit chunks, returns waited ns |
| `streamstart_USBSID`, `streamstop_USBSID`, `streamrunning_USBSID`, `streamquery_USBSID`, `readcached_USBSID`, `getsidmemory_USBSID`, `getstreamstate_USBSID`, `setstreamcallback_USBSID` | stream (`USBSID_SID_STREAM`). Rate 50, 60, 250, 500, 1000 or 0 (50). `streamstop_USBSID` returns `-1` for `NULL` |

C types: `USBSIDdevinfo { char serial[64]; uint8_t bus; uint8_t port_path_len; uint8_t port_path[8]; }`, `USBSIDcloneresult`, `USBSIDclonecaps` (fields as the C++ structs), with stream `USBSIDstreamstate` and `USBSIDstreamcb`.

# Reference: USBSID_Manager

Header `USBSID_Manager.h`, global class (no namespace). Opens every attached board, each as isolated `USBSID_Class`, and presents all SIDs as logical SIDs `0 .. TotalSIDs()-1`. Register arguments are board local, as for a single board. A SID lives at `local_slot * 0x20` of its board.  
Copy and assignment are deleted. The destructor calls `CloseAll()`.

| Function | Description |
|---|---|
| `static std::vector<USBSID_DeviceInfo> Enumerate(void)` | List boards, none opened |
| `bool OpenAll(const std::vector<std::string> &serials = {}, bool start_threaded = true, bool with_cycles = true)` | Close any open boards, then open. Empty `serials`: all boards in USB enumeration order. Else only those, in that order (`board_index` 0 = `serials[0]`). Skips absent serials and failed opens. `false` when no board opened. Builds the logical map |
| `void CloseAll(void)` | Close all boards |
| `void StartAll(void)` | Issue the reset equivalent to each board back to back, for a coarse synchronized start |
| `int TotalSIDs(void) const`, `int BoardCount(void) const` | Counts |
| `const std::vector<BoardInfo>& Boards(void) const` | Per board info |
| `const std::vector<LogicalSlot>& LogicalMap(void) const` | Logical SID to board mapping |
| `USBSID_Class* Board(int index)` | Borrow a board for direct calls (command channel). `nullptr` out of range. Owned by the manager |
| `int FirmwareVersionInt(int board) const` | Cached firmware version integer, `-1` for invalid board or unknown |
| `int GetStereo(int board)` | `1`, `0` or `-1` |
| `void SetStereoAll(int state)` | `USBSID_SetStereo()` on every board |
| `bool RefreshBoardInfo(int board)` | Re-read `numsids`, `fmoplsid`, `pcbversion`, socket config, rebuild the map. Logical numbering may change: stop playback and flush first. `false` for an invalid board or failed read (state unchanged) |
| `void WriteRing(int logical_sid, uint8_t reg, uint8_t val)` | Plain ring write on the owning board. Out of range: ignored |
| `void WriteRingCycled(int logical_sid, uint8_t reg, uint8_t val, uint16_t cycles)` | Cycled ring write |
| `void WriteRingCycledN(int logical_sid, const uint8_t *items, int count)` | Batch of `count` x 4 bytes in one lock |
| `unsigned char Read(int logical_sid, uint8_t reg)` | Read. `0` for an unknown SID. Boards opened threaded return `0xFF` (see `USBSID_Read()`). Use `ReadMulti()` with threaded boards |
| `int ReadMulti(int logical_sid, const uint8_t *regs, uint8_t *out, int n)` | `n` (1 to 63) registers, `n` or `-1` |
| `int RingFreeBytes(int logical_sid)` | Free ring bytes of the owning board, `0` for an unknown SID. No overflow protection: check before writing |
| `void FlushBoard(int logical_sid)` | Flush the owning board only |
| `bool BoardLost(int board_index)`, `bool AnyBoardLost(void)` | Unplugged or no longer accepting writes. Close and open again |
| `void FlushAll()`, `ResetAllRegistersAll()`, `UnMuteAll()`, `MuteAll()`, `SetMutedAll(bool)`, `SetBufferSizeAll(int)`, `ResetRingBufferAll()`, `RestartRingBufferAll()` | Broadcast to every board, in open order |
| `void SetClockRateAll(long hz, bool suspend_sids)` / `(..., bool force)` | Broadcast clock change |
| `int StreamStartAll(int rate_hz)`, `void StreamStopAll(void)`, `int ReadCached(int logical_sid, uint8_t reg)` | Stream (`USBSID_SID_STREAM`). `StreamStartAll` returns boards streaming, skips boards without stream interface. `ReadCached` returns `-1` without data |

```cpp
struct BoardInfo {
  std::string serial;
  int index = -1;           // 0 based, open order
  int numsids = 0;          // 1 to 4
  int fmoplsid = -1;        // -1 if none
  int pcbversion = -1;      // e.g. 10, 13, 15
  bool socketconfig_valid = false;
  uint8_t socketconfig[SOCKET_BUFFER_SIZE] = {0};  // cached raw reply
};
struct LogicalSlot {
  int board_index;
  int local_slot;           // SID number on its board, 0 based
  int sid_type;             // 0 unknown, 1 N/A, 2 MOS8580, 3 MOS6581, 4 FMopl
  int socket;               // 1 or 2, first socket for a mirrored SID, 0 unknown
};
```

Slots of a board are listed in that board's own SID order, following flipped and mixed socket presets. Remapping to player or emulator numbering is up to the caller.

## HardSID 4U and UPlay

Optional, off by default: with `USBSID_HARDSID` defined for the whole project, `USBSID_Manager` also plays on a HardSID 4U or UPlay.  
See [HARDSID.md](HARDSID.md).

# Reference: C interface USBSIDManagerInterface.h

Includes `USBSIDInterface.h`. Handle type `USBSIDmgr` (`void *`). Board enumeration: `enumerate_USBSID()`.

| C function | Description |
|---|---|
| `USBSIDmgr create_USBSIDMgr(void)` | Allocate. `NULL` on failure |
| `void close_USBSIDMgr(mgr)` | Close all boards and free the handle |
| `bool openall_USBSIDMgr(mgr, const char *const *serials, size_t count, bool start_threaded, bool with_cycles)` | `OpenAll`. `NULL` and `0` open all boards. `true` when one or more opened |
| `void closeall_USBSIDMgr(mgr)`, `void startall_USBSIDMgr(mgr)` | `CloseAll`, `StartAll` |
| `int totalsids_USBSIDMgr(mgr)`, `int boardcount_USBSIDMgr(mgr)` | Counts |
| `bool getboardinfo_USBSIDMgr(mgr, int board, USBSIDboardinfo *out)` | Copy board info. `false` out of range |
| `bool getlogicalslot_USBSIDMgr(mgr, int logical_sid, USBSIDlogicalslot *out)` | Copy mapping. `false` out of range |
| `int getslotsocket_USBSIDMgr(mgr, int logical_sid)` | Socket of a logical SID: `1` or `2`, first socket for a mirrored SID, `0` without socket config, `-1` out of range |
| `int getfirmwareversionint_USBSIDMgr(mgr, int board)` | `-1` if unknown or out of range |
| `int getstereo_USBSIDMgr(mgr, int board)`, `void setstereoall_USBSIDMgr(mgr, int state)` | Audio switch |
| `bool refreshboardinfo_USBSIDMgr(mgr, int board)` | `RefreshBoardInfo` |
| `USBSIDitf board_USBSIDMgr(mgr, int board)` | Borrow a board as `USBSIDitf` for `USBSIDInterface.h` calls. `NULL` out of range. Never pass it to `close_USBSID()`. Invalid after `closeall_USBSIDMgr()` or `close_USBSIDMgr()` |
| `void writering_USBSIDMgr(mgr, int logical_sid, uint8_t reg, uint8_t val)` | Plain ring write |
| `void writeringcycled_USBSIDMgr(mgr, int logical_sid, uint8_t reg, uint8_t val, uint16_t cycles)` | Cycled ring write |
| `void writeringcycledn_USBSIDMgr(mgr, int logical_sid, const uint8_t *items, int count)` | Batch |
| `unsigned char read_USBSIDMgr(mgr, int logical_sid, uint8_t reg)` | Read |
| `int readmulti_USBSIDMgr(mgr, int logical_sid, const uint8_t *regs, uint8_t *out, int n)` | `n` (1 to 63), `n` or `-1` |
| `int ringfreebytes_USBSIDMgr(mgr, int logical_sid)` | Free ring bytes, `0` for an unknown SID |
| `void flushboard_USBSIDMgr(mgr, int logical_sid)` | Flush owning board |
| `bool boardlost_USBSIDMgr(mgr, int board_index)`, `bool anyboardlost_USBSIDMgr(mgr)` | Lost state |
| `flushall_USBSIDMgr`, `resetringbufferall_USBSIDMgr`, `resetallregistersall_USBSIDMgr`, `unmuteall_USBSIDMgr`, `muteall_USBSIDMgr` | Broadcast |
| `void setmutedall_USBSIDMgr(mgr, bool muted)` | Broadcast `USBSID_SetMuted` |
| `void setclockrateall_USBSIDMgr(mgr, long hz, bool suspend)` / `setclockrateallforced_USBSIDMgr(mgr, long, bool, bool force)` | Broadcast clock change |
| `int streamstartall_USBSIDMgr(mgr, int rate_hz)`, `void streamstopall_USBSIDMgr(mgr)`, `int readcached_USBSIDMgr(mgr, int logical_sid, uint8_t reg)` | Stream (`USBSID_SID_STREAM`) |

```c
typedef struct {
  char serial[USBSID_SERIAL_LEN];
  int index, numsids, fmoplsid, pcbversion;
  bool socketconfig_valid;
  uint8_t socketconfig[USBSID_SOCKETCONFIG_LEN];
} USBSIDboardinfo;

typedef struct { int board_index; int local_slot; int sid_type; } USBSIDlogicalslot;
```

# Examples

Both compile without hardware and open the first board when run.

## C++, one board

```cpp
#include <cstdio>
#include "USBSID.h"

using namespace USBSID_NS;

int main(void)
{
  USBSID_Class us;

  /* Threaded, cycled ring mode */
  if (us.USBSID_Init(true, true) < 0) {
    std::fprintf(stderr, "no USBSID-Pico found\n");
    return 1;
  }
  us.USBSID_SetClockRate(PAL, true);

  /* Volume 15, then voice 1 gate, spacing 19 cycles minus 1 = 18 */
  us.USBSID_WriteRingCycled(0x18, 0x0F, 0);
  us.USBSID_WriteRingCycled(0x00, 0x1D, 18);
  us.USBSID_WriteRingCycled(0x01, 0x10, 18);
  us.USBSID_WriteRingCycled(0x04, 0x11, 18);
  us.USBSID_Flush();

  if (us.USBSID_IsDeviceLost()) std::fprintf(stderr, "board lost\n");
  us.USBSID_Reset();
  us.USBSID_Close();
  return 0;
}
```

```shell
g++ -std=c++17 -I src example.cpp src/*.cpp $(pkg-config --cflags --libs libusb-1.0) -pthread -o example
```

## C, one board

```c
#include <stdio.h>
#include "USBSIDInterface.h"

int main(void)
{
  USBSIDitf us = create_USBSID();
  if (us == NULL) return 1;

  /* Threaded, cycled ring mode */
  if (init_USBSID(us, true, true) < 0) {
    fprintf(stderr, "no USBSID-Pico found\n");
    close_USBSID(us);
    return 1;
  }
  setclockrate_USBSID(us, 985248, true);  /* PAL */

  writeringcycled_USBSID(us, 0x18, 0x0F, 0);
  writeringcycled_USBSID(us, 0x00, 0x1D, 18);  /* spacing 19 cycles minus 1 */
  writeringcycled_USBSID(us, 0x01, 0x10, 18);
  writeringcycled_USBSID(us, 0x04, 0x11, 18);
  flush_USBSID(us);

  if (devicelost_USBSID(us)) fprintf(stderr, "board lost\n");
  reset_USBSID(us);
  close_USBSID(us);
  return 0;
}
```

```shell
cc -std=c99 -I src -c example.c -o example.o
g++ example.o src/*.cpp -I src $(pkg-config --cflags --libs libusb-1.0) -pthread -o example
```

## C++, all boards

```cpp
#include <cstdio>
#include "USBSID_Manager.h"

int main(void)
{
  USBSID_Manager mgr;
  if (!mgr.OpenAll({}, true, true)) {
    std::fprintf(stderr, "no board opened\n");
    return 1;
  }
  std::printf("%d board(s), %d SID(s)\n", mgr.BoardCount(), mgr.TotalSIDs());
  mgr.WriteRingCycled(0, 0x18, 0x0F, 0);
  mgr.FlushAll();
  mgr.CloseAll();
  return 0;
}
```
