# Java driver API

Java driver for USBSID-Pico boards, in [java/usbsid-usb-driver-library-java](../java/usbsid-usb-driver-library-java). Package `usbsid`.

- [Coordinates and release](#coordinates-and-release)
- [Requirements](#requirements)
- [Lifecycle](#lifecycle)
- [Cycle timing](#cycle-timing)
- [Threading and ring buffer](#threading-and-ring-buffer)
- [Board selection](#board-selection)
- [Driver selection](#driver-selection)
- [Reference: IUSBSID](#reference-iusbsid)
- [Reference: static methods of USBSIDDevice](#reference-static-methods-of-usbsiddevice)
- [Reference: Config types](#reference-config-types)
- [Example](#example)

# Coordinates and release

```xml
<dependency>
  <groupId>usbsid</groupId>
  <artifactId>usbsid-usb-driver-library-java</artifactId>
  <version>1.3.1</version>
</dependency>
```

Version `1.3.1` is `<version>` in `pom.xml` at time of writing. The artifact is not on Maven Central. Install a release into the local repository:

```shell
mvn install:install-file -Dfile=usbsid-usb-driver-library-java-<version>.jar \
  -DpomFile=usbsid-usb-driver-library-java-<version>.pom
```

Or build from source in `java/usbsid-usb-driver-library-java` with `mvn clean install`.

Release: push a tag `java-v<version>` (for example `java-v1.3.1`, also `java-v1.2`). Workflow [release-java.yml](../.github/workflows/release-java.yml) builds, tests and publishes `usbsid-usb-driver-library-java-<version>.jar`, `usbsid-usb-driver-library-java-<version>.pom` (the dependency reduced POM) and `SHA256SUMS` on a GitHub release. The tag version must equal `<version>` in `pom.xml`, or packaging fails. C/C++ driver tags (`v<x.y.z>`) are separate.

The jar is shaded but excludes `org/**` and `javax/usb/**`. usb4java and the javax.usb API are not inside it. Resolve them through the `.pom` (Maven, Gradle) or add them to your classpath.

# Requirements

- Java 17 (`maven.compiler.release` 17 in `pom.xml`).
- Dependencies from `pom.xml`: `org.usb4java:usb4java-javax:1.3.0` and `org.usb4java:usb4java:1.3.0` (native libusb4java comes with them). TestNG 6.14.3 for tests only.
- A USBSID-Pico board (USB VID `0xCAFE`, PID `0x4011`).
- Access to the USB device. Linux normally needs a udev rule for the device. This repository ships none. See the USBSID-Pico firmware repository.
- Windows: libusb needs UsbDk (default), WinUSB or the vendor interface driver, see [Driver selection](#driver-selection).

# Lifecycle

```java
USBSID us = new USBSID();
if (us.USBSID_init() < 0) { /* open failed */ }
// ... writes ...
us.USBSID_flushring(2000);
us.USBSID_exit();
```

1. Optional, before init: `settargetserial_USBSID()` or `settargetindex_USBSID()`, `setdriver_USBSID()`.
2. `USBSID_init()`: opens the device and starts a daemon driver thread (`USBSID Thread`) with a ring buffer. Returns `0` on success, `-1` on failure. A second init while open logs a warning and returns `-1`. After a failed open `getopenerror_USBSID()` holds the libusb error code.
3. Write and read, see [IUSBSID](#reference-iusbsid).
4. `USBSID_flushring()` to send queued writes. `USBSID_exit()` drops queued writes, stops the thread, sends a SID reset and closes the board.

`USBSIDDevice` keeps device state in static fields: one board is open per JVM. All instance methods act on that board.

# Cycle timing

A cycled write carries a delay value. The board spends **delay + 1** PHI2 cycles on it, write cycle included.

| Host path | Value to send |
|---|---|
| USB (CDC or WebUSB), any driver or own protocol code | spacing since previous write **minus 1**, 0 stays 0 |
| Network SID Device (NSD) | spacing unchanged, firmware subtracts: **do not** subtract in host |

The driver sends values as given. Subtract in emulator or player code:

```java
short delay = (short) ((spacing > 0) ? (spacing - 1) : 0);
```

Without this every write plays one cycle late. With matching board clock and continuous writes the lag keeps growing, digi tunes can click or skip.  
Cycles are 16 bit. A `short` argument is read as unsigned (0 to 65535).

# Threading and ring buffer

- `USBSID_writeclkdbuffer()` puts a write (4 bytes: address, data, cycles high, cycles low) into the ring buffer. The driver thread packs writes into USB packets of up to 15 writes and sends them. The ring is single producer: call the write methods from one thread.
- Ring size: 8192 to 65535 bytes (`USBSID_init(Integer...)`; a smaller value falls back to 8192). Minimum head/tail distance before the thread sends: default 64, minimum 16 (a smaller value falls back to 64).
- The ring has no overflow protection. Writing faster than the thread sends overwrites unsent data. Check `USBSID_ringfree()` (4 bytes per write) for backpressure.
- Driver thread blocks when the USB queue is full. The play time of packets in flight is capped (default 30 ms). Set the system property `usbsid.maxinflight` (ms, `USBSIDDevice.MAX_INFLIGHT_PROPERTY`) to change it.
- `USBSID_setflush()` raises a flush flag: the thread sends everything waiting in a following packet.
- `USBSID_flushring()` and `USBSID_flushring(int)` wait until queued writes are sent and completed. `USBSID_discard(int)` drops queued writes and packets not yet on the wire. `USBSID_resetringbuffer()` drops queued writes only.
- Reads (`USBSID_read()`, `USBSID_readmulti()`) drain the ring first and keep write order. Requests and replies run one at a time.
- `USBSID_clkdwrite()` bypasses the ring and sends one packet at once.
- Methods on one `USBSID` instance are written for this model: one producer, one driver thread, config and read calls from any thread (serialised by a lock). Do not call `USBSID_exit()` while another thread writes.

# Board selection

Static methods of `USBSIDDevice` (inherited by `USBSID`). Without a target `USBSID_init()` opens the first board found.

| Method | Description |
|---|---|
| `List<DeviceInfo> enumerate_USBSID()` | List attached boards in bus and port path order. Opens each board briefly, claims none. Unmodifiable list, empty without board or on failure |
| `void settargetserial_USBSID(String serial)` | Select board by serial number, case insensitive. Empty or `null`: no serial target. Wins over index target |
| `void settargetindex_USBSID(int index)` | Select board by `DeviceInfo.index`. Negative: no index target. libusb drivers only: usbx without serial target fails to open |
| `String getserial_USBSID()` | Serial of the open board, empty when closed or unreadable |

Target applies to every following open until changed. Open fails when no board matches. Windows with non default driver (default: UsbDk): call `setdriver_USBSID()` before `enumerate_USBSID()`.

`USBSIDDevice.DeviceInfo` (immutable):

| Field or method | Description |
|---|---|
| `String serial` | Serial number, empty when unreadable |
| `String product` | Product string, empty when unreadable |
| `int bus` | USB bus number, `0` when unknown |
| `List<Integer> portPath` | Port numbers from root hub to board, unmodifiable |
| `int index` | Position in bus and port path order |
| `String portPathString()` | Port path joined with dots, e.g. `"1.4"` |

# Driver selection

`USBSIDDevice.setdriver_USBSID(String driver)` selects the USB backend. Call it before `USBSID_init()` and before `enumerate_USBSID()`. `USBSID_init(String driver, int ringsize, int diffsize)` does both steps.

| Value | Backend |
|---|---|
| `"usbx"` | javax.usb (usb4java-javax) |
| `"libusb"` | usb4java (libusb), UsbDk on Windows |
| `"libusb-winusb"` | libusb with WinUSB |
| `"libusb-vendor"` | libusb with WinUSB on the vendor interface |
| anything else | `usbx` |

Default without a call: `usbx` on Linux and macOS, `libusb` with UsbDk on Windows.

# Reference: IUSBSID

`public interface IUSBSID`, implemented by `usbsid.USBSID`. Methods marked default in the interface have a stub body and a real implementation in `USBSID`.

## Open and close

| Method | Description |
|---|---|
| `int USBSID_init(Integer... buffsize)` | Open with `buffsize[0]` ring bytes and `buffsize[1]` diff bytes (both optional). `0` ok, `-1` failure |
| `int USBSID_init()` | Open with defaults (ring 8192, diff 64) |
| `int USBSID_init(String driver, int ringsize, int diffsize)` | `setdriver_USBSID(driver)`, then open |
| `void USBSID_exit()` | Drop queued writes, stop the thread, close the board. Logs a warning when not open |

## Writes

| Method | Description |
|---|---|
| `void USBSID_writeclkdbuffer(byte addr, byte data, short cycles)` | Queue a cycled write in the ring. Does nothing before init |
| `void USBSID_clkdwrite(byte addr, byte data, short cycles)` | Send one cycled write packet at once, bypassing the ring |
| `void USBSID_setflush()` | Raise the flush flag, see [Threading](#threading-and-ring-buffer) |
| `boolean USBSID_flushring()` | Send all queued writes and wait for the last USB transfer. Blocks up to about 3 s. `false` without a running thread, on timeout, on a failed transfer or a lost device |
| `boolean USBSID_flushring(int timeout_ms)` | Like above with one time limit (1 or more). Also `false` when a reset or discard happened meanwhile |
| `boolean USBSID_discard(int timeout_ms)` | Drop queued writes and packets waiting for transfer. A packet on the wire completes. `true` when ring and USB queue are empty |
| `void USBSID_resetringbuffer()` | Drop queued writes and a partly built packet. Waits up to 100 ms for the driver thread |
| `int USBSID_ringfree()` | Free ring bytes, `0` without a running thread |
| `void USBSID_delay(short cycles)` | Busy wait for `cycles` SID cycles, counted from the previous delay (host side pacing) |

## Control

| Method | Description |
|---|---|
| `void USBSID_reset(byte volume)` | Reset SIDs. `volume == 0` also mutes, above 0 unmutes |
| `void USBSID_resetallregisters()` | Reset registers of all SIDs |
| `void USBSID_setclock(double CpuClock)` | Set the board clock. Accepts `CLK` values 1000000, 985248, 1022727, 1023440, 1022730. Unknown values are ignored with a warning |
| `int USBSID_setstereo(int stereo)` | Set mono or stereo. Returns the argument, `-1` on exception |
| `boolean USBSID_isdevicelost()` | Unplugged or OUT transfers keep failing. Close and reopen |

## Reads and board info

| Method | Description |
|---|---|
| `int USBSID_read(int addr)` | Read one SID register (0 to 255) after draining the ring. Reply wait 1 s. `-1` on invalid address, closed device, failed send, timeout or exception. Boards with an unacknowledged config (v1.5+ PCB) do not answer reads |
| `int[] USBSID_readmulti(int[] regs)` | Read 1 to 63 registers in one round trip. Firmware below 0.8.1 gets single reads. `null` on invalid argument, closed device or failed read |
| `byte[] USBSID_getsocketconfig()` | Raw socket config, 12 bytes |
| `int[] USBSID_parsesocketconfig(byte[] socketcfg)` | Parse into 16 ints: socket 1 enabled, dual, chip type, SID 1 type, SID 2 type (indexes 0 to 4); socket 2 same (5 to 9); SIDs on socket 1, SIDs on socket 2, total (10 to 12); mirrored, flipped, mixed (13 to 15) |
| `int USBSID_getsocketsidtype(int socket, int sidno, byte[] socketcfg)` | SID type of SID 1 or 2 on socket 1 or 2 |
| `int USBSID_sidtypebysidno(int sidno, byte[] socketcfg)` | SID type at address `sidno * 0x20`, `sidno` 0 to 3, follows flipped and mixed sockets. `1` (N/A) without a SID there |
| `int USBSID_getnumsids()` | Number of SIDs configured |
| `String USBSID_getpcbversion()` | PCB version string, e.g. `"1.5"` |
| `String USBSID_getfwversion()` | Firmware version string |
| `int USBSID_getfeatures()` | `Config.Feature` bit mask, `-1` on failure |
| `int USBSID_getfwversionint()` | Firmware version integer (81 = 0.8.1), read once per open, `-1` on failure |

## Raw commands

| Method | Description |
|---|---|
| `void USBSID_sendconfigcommand(int command, Byte... args)` | Send a config command, `command` from `Config.Cfg` (`Cfg.<NAME>.get()`) |
| `byte[] USBSID_rwconfigcommand(int command, int len, Byte... args)` | Send a config command and read `len` reply bytes. `null` on exception |

## Clone chip

| Method | Description |
|---|---|
| `Config.CloneResult USBSID_clonesetsidtype(int socket, int sid, int type, int variant)` | Set SID type of a clone chip SID. `socket` and `sid` 1 or 2, `type` 2 = 8580, 3 = 6581, 4 = FMOpl, `variant` 0 = chip default. Waits up to 10 s. `null` on invalid argument, short reply or exception |
| `int[] USBSID_clonesync(int socketMask)` | Push SID types to clone chips. Bit 0 socket 1, bit 1 socket 2, 0 = both. Waits up to 30 s. Returns 4 `CloneStatus` values (S1 SID1, S1 SID2, S2 SID1, S2 SID2), `0xFF` = not selected. `null` on failure |
| `Config.CloneCaps USBSID_clonegetcaps(int socket, int sid)` | Capabilities, `null` on invalid argument or failure |

# Reference: static methods of USBSIDDevice

| Method | Description |
|---|---|
| `List<DeviceInfo> enumerate_USBSID()` | See [Board selection](#board-selection) |
| `void settargetserial_USBSID(String)`, `void settargetindex_USBSID(int)`, `String getserial_USBSID()` | See [Board selection](#board-selection) |
| `void setdriver_USBSID(String driver)` | See [Driver selection](#driver-selection) |
| `boolean isOpen()` | Device is open |
| `boolean isDeviceLost()` | Same as `USBSID_isdevicelost()` |
| `int getopenerror_USBSID()` | libusb error code of the last failed open, `0` without one |
| `boolean isWinblows()` | Running on Windows |
| `void open_USBSID()`, `void close_USBSID()` | Low level open and close. Prefer `USBSID_init()` and `USBSID_exit()` |
| `void asyncWrite(byte[] buffer)`, `boolean tryAsyncWrite(byte[] buffer)` | Send a raw packet (at most 64 bytes) without waiting. `tryAsyncWrite` does not throw and returns `true` when accepted |
| `void syncWrite(byte[])`, `byte[] syncRead(byte[], int len)`, `byte[] syncRead(byte[], int len, int timeout_ms)`, `byte[] syncReadActual(byte[], int len, int timeout_ms)` | Raw synchronous transfers |
| `void sendCommand(byte command, Byte... subcommands)` | Send a command packet |
| `void sendConfigCommand(...)`, `byte[] rwConfigCommand(...)`, `byte[] rwConfigCommandTimeout(...)`, `byte[] rwConfigCommandActual(...)` | Config command send and request/reply variants |
| `MAX_INFLIGHT_PROPERTY` | System property name `usbsid.maxinflight` |

# Reference: Config types

`usbsid.Config`:

| Type | Content |
|---|---|
| `enum CLK` | `DEFAULT` 1000000, `PAL` 985248, `NTSC` 1022727, `DREAN` 1023440, `NTSC2` 1022730 (`get()`, `getCLK(int)`) |
| `enum Cfg` | Config command ids (`get()` returns the byte) |
| `enum Feature` | `RP2350` 0x01, `RGBVU` 0x04, `PIOUART` 0x08, `NET` 0x10, `NSD` 0x20, `SIDSTREAM` 0x40, `EMULATOR` 0x80. `isSet(int features)` tests a `USBSID_getfeatures()` result |
| `enum CloneStatus`, `ClonePersist`, `CloneCapsFlags` | Clone chip status values |
| `class CloneResult` | `status`, `type`, `variant`, `persisted`, `isOk()`, `getStatus()` |
| `class CloneCaps` | `chipType`, `sidTypes`, `variants8580`, `variants6581`, `persistence`, `flags`, `status`, `variantsFMOpl`, `isOk()`, `hasFlag(CloneCapsFlags)` |
| constants | `CLONE_CAPS_LEN` 8, `FW_VERSION_BATCH_READ` 81, `MAX_BATCH_READ` 63 |

# Example

```java
import java.util.List;
import usbsid.USBSID;
import usbsid.USBSIDDevice.DeviceInfo;

public class Example {
  public static void main(String[] args) {
    List<DeviceInfo> boards = USBSID.enumerate_USBSID();
    for (DeviceInfo b : boards) System.out.println(b);
    if (!boards.isEmpty()) USBSID.settargetserial_USBSID(boards.get(0).serial);

    USBSID us = new USBSID();
    if (us.USBSID_init() < 0) {
      System.err.println("no USBSID-Pico found");
      return;
    }
    us.USBSID_setclock(985248);  /* PAL */

    /* Volume 15, then gate voice 1, spacing 19 cycles minus 1 = 18 */
    us.USBSID_writeclkdbuffer((byte) 0x18, (byte) 0x0F, (short) 0);
    us.USBSID_writeclkdbuffer((byte) 0x00, (byte) 0x1D, (short) 18);
    us.USBSID_writeclkdbuffer((byte) 0x01, (byte) 0x10, (short) 18);
    us.USBSID_writeclkdbuffer((byte) 0x04, (byte) 0x11, (short) 18);
    us.USBSID_setflush();

    if (!us.USBSID_flushring(2000)) System.err.println("flush failed");
    if (us.USBSID_isdevicelost()) System.err.println("board lost");
    us.USBSID_exit();
  }
}
```

Compile against sources (needs usb4java, usb4java-javax, javax.usb API and commons-lang3 jars on the classpath, for example from `mvn dependency:build-classpath`):

```shell
javac --release 17 -cp "$CP" -d out java/usbsid-usb-driver-library-java/src/main/java/usbsid/*.java Example.java
java -cp "out:$CP" Example
```

Or against a built jar: `javac -cp usbsid-usb-driver-library-java-<version>.jar:$CP Example.java`.
