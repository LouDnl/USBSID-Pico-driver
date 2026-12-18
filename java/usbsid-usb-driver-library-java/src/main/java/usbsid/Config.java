/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * Config.java (Java driver)
 * This file is part of USBSID-Pico-driver (https://github.com/LouDnl/USBSID-Pico-driver)
 * File author: LouD
 *
 * USBSID-Pico-driver
 * Copyright (C) 2025-2026  LouD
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
 * Additional permission under GNU GPL version 3 section 7
 *
 * If you modify this Program, or any covered work, by linking or combining it
 * with Clojure or any other library licensed under the Eclipse Public License
 * 1.0 or 2.0 (or a modified version of such a library), containing parts
 * covered by the terms of the Eclipse Public License, the licensors of this
 * Program grant you additional permission to convey the resulting work.
 * Corresponding Source for a non-source form of such a combination shall
 * include the source code for the parts of those libraries used as well as
 * that of the covered work.
 *
 */

package usbsid;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public class Config /* implements IConfig */ {

  /** Length of the CLONE_CAPS reply. */
  public static final int CLONE_CAPS_LEN = 8;
  /** Firmware version integer from which batch READ exists, 81 = 0.8.1. */
  public static final int FW_VERSION_BATCH_READ = 81;
  /** Maximum register count of one batch READ. */
  public static final int MAX_BATCH_READ = 63;

  public enum CLK {
    DEFAULT(1000000),  /* 1 MHz     = 1 us */
    PAL(985248),       /* 0.985 MHz = 1.014973 us */
    NTSC(1022727),     /* 1.023 MHz = 0.977778 us */
    DREAN(1023440),    /* 1.023 MHz = 0.977097 us */
    NTSC2(1022730),;   /* 1.023 MHz = 0.977778 us */

    private int clk;
    private CLK(int clk) { this.clk = clk; }
    private static final Map<Integer, CLK> lookup = Collections.unmodifiableMap(
      Arrays.asList(CLK.values()).stream().collect(Collectors.toMap(CLK::get, Function.identity())));
    public int get() { return clk; }
    public static CLK getCLK(int clk) { return lookup.get(clk); }
    public static int clkID(CLK clock) {
      switch (clock) {
        case DEFAULT:
          return 0;
        case PAL:
          return 1;
        case NTSC:
          return 2;
        case DREAN:
          return 3;
        case NTSC2:
          return 4;
        default:
          break;
      }
      return 1;
    }
    public static int IDclk(int clock) {
      switch (clock) {
        case 0:
          return CLK.DEFAULT.get();
        case 1:
          return CLK.PAL.get();
        case 2:
          return CLK.NTSC.get();
        case 3:
          return CLK.DREAN.get();
        case 4:
          return CLK.NTSC2.get();
        default:
          break;
      }
      return CLK.PAL.get();
    }
  }

  public enum Cfg {
    RESET_USBSID((byte)0x20),  /* Resets the MCU including its USB connection */

    READ_CONFIG((byte)0x30),  /* Read full config as bytes */
    APPLY_CONFIG((byte)0x31),  /* Apply config from memory */
    SET_CONFIG((byte)0x32),  /* Set single config item */
    SAVE_CONFIG((byte)0x33),  /* Save and load config and then reboot */
    SAVE_NORESET((byte)0x34),  /* Save, load and apply config */
    RESET_CONFIG((byte)0x35),  /* Reset to default settings */
    WRITE_CONFIG((byte)0x36),  /* Write full config as bytes */
    READ_SOCKETCFG((byte)0x37),  /* Read socket config as bytes */
    RELOAD_CONFIG((byte)0x38),  /* Reload and apply stored config from flash */
    READ_NUMSIDS((byte)0x39),  /* Returns the number of SIDs in byte 0 */
    READ_FMOPLSID((byte)0x3A),  /* Returns the sidno for FMOpl 1~4, 0 is disable  */
    READ_CONFIGACK((byte)0x3F),  /* Returns 1 if socket power is disabled and read/writes are dropped */

    SINGLE_SID((byte)0x40),  /* Single SID Socket One */
    DUAL_SID((byte)0x41),  /* Dual SID Socket One */
    QUAD_SID((byte)0x42),  /* Four SID's in 2 sockets */
    TRIPLE_SID((byte)0x43),  /* Two SID's in socket One, One SID in socket two */
    TRIPLE_SID_TWO((byte)0x44),  /* One SID in Socket One, Two SID's in socket two */
    MIRRORED_SID((byte)0x45),  /* Socket Two is linked to Socket One */
    DUAL_SOCKET1((byte)0x46),  /* Two SID's in socket One, Socket Two disabled */
    DUAL_SOCKET2((byte)0x47),  /* Two SID's in socket Two, Socket One disabled */
    DUAL_FLIPPED((byte)0x48),  /* Two SID's in 2 sockets, sockets flipped */
    QUAD_FLIPPED((byte)0x49),  /* Four SID's in 2 sockets, sockets flipped */
    QUAD_MIXED((byte)0x4A),  /* Four SID's in 2 sockets, mixed addresses */
    QUAD_FLIPMIX((byte)0x4B),  /* Four SID's in 2 sockets, sockets flipped and addresses flipped */
    HOTFLIP_SOCKETS((byte)0x4F),  /* Socket Two is Socket One and vice versa */

    SET_CLOCK((byte)0x50),  /* Change SID clock frequency by array id */
    DETECT_SIDS((byte)0x51),  /* Try to detect the SID types per socket */
    TEST_ALLSIDS((byte)0x52),  /* Runs a very long test on all SID's */
    TEST_SID1((byte)0x53),  /* Runs a very long test on SID 1 */
    TEST_SID2((byte)0x54),  /* Runs a very long test on SID 2 */
    TEST_SID3((byte)0x55),  /* Runs a very long test on SID 3 */
    TEST_SID4((byte)0x56),  /* Runs a very long test on SID 4 */
    GET_CLOCK((byte)0x57),  /* Returns the clockrate as array id in byte 0 */
    LOCK_CLOCK((byte)0x58),  /* Locks the clockrate from being changed, saved in config */
    STOP_TESTS((byte)0x59),  /* Interrupt any running SID tests */
    DETECT_CLONES((byte)0x5A),  /* Detect clone SID types */
    AUTO_DETECT((byte)0x5B),  /* Run auto detection routine (fallback/workaround for rp2350 bug) */
    CLONE_SET_SIDTYPE((byte)0x5C),  /* Byte 2 = socket 1/2, byte 3 = SID 1/2, byte 4 = SIDType, byte 5 = variant, 4 byte reply {CloneStatus, type, variant, persisted} */
    CLONE_SYNC((byte)0x5D),  /* Byte 2 = socket mask, bit 0 socket 1, bit 1 socket 2, 0 = both, 4 byte reply {CloneStatus S1 SID1, S1 SID2, S2 SID1, S2 SID2} */
    CLONE_CAPS((byte)0x5E),  /* Byte 2 = socket 1/2, byte 3 = SID 1/2, 8 byte reply, see CLONE_CAPS reply layout */

    LOAD_MIDI_STATE((byte)0x60),
    SAVE_MIDI_STATE((byte)0x61),
    RESET_MIDI_STATE((byte)0x62),
    SET_MIDI_UART((byte)0x63),  /* Byte 2 = 0/1, byte 3 = GPIO, MIDI UART in, RP2350A only (auto save and reboot on change) */

    USBSID_VERSION((byte)0x80),  /* Read version identifier as uint32_t */
    US_PCB_VERSION((byte)0x81),  /* Read PCB version */
    US_FEATURES((byte)0x82),  /* Read compiled firmware features, 1 byte reply of Feature bits */

    RESTART_BUS((byte)0x85),  /* Restart DMA & PIO */
    RESTART_BUS_CLK((byte)0x86),  /* Restart PIO clocks */
    SYNC_PIOS((byte)0x87),  /* Sync PIO clocks */
    TOGGLE_AUDIO((byte)0x88),  /* Toggle mono <-> stereo (v1.3+ boards only) */
    SET_AUDIO((byte)0x89),  /* Set mono <-> stereo (v1.3+ boards only) */
    LOCK_AUDIO((byte)0x90),  /* Locks the audio switch into it's current state (v1.3+ boards only) */
    GET_AUDIO((byte)0x91),  /* Get current audio switch setting */

    CONFIG_ACK((byte)0xFA),  /* Acknowledge the current configuration and switch on regulators (v1.5+ boards only) */
    SOCKET_DETECT((byte)0xFD),;  /* Disable/enable automatic socket change detection on boot (v1.5+ boards only) */

    private byte cmd;
    private Cfg(byte cmd) { this.cmd = cmd; }
    private static final Map<Byte, Cfg> lookup = Collections.unmodifiableMap(
      Arrays.asList(Cfg.values()).stream().collect(Collectors.toMap(Cfg::get, Function.identity())));
    public byte get() { return cmd; }
    public static Cfg getCfgCmd(byte cmd) { return lookup.get(cmd); }
}

  /** Bits of the US_FEATURES reply, bit 1 (0x02) is unused. */
  public enum Feature {
    RP2350(0x01),  /* Pico2 (RP2350), unset on Pico1 (RP2040) */
    RGBVU(0x04),  /* RGB LED onboard */
    PIOUART(0x08),  /* PIO UART */
    NET(0x10),  /* WiFi/Bluetooth or USB net */
    NSD(0x20),  /* Network SID Device */
    SIDSTREAM(0x40),  /* SID stream interface (USB interface 7) built in */
    EMULATOR(0x80),;  /* Embedded SID player and emulator */

    private int bit;
    private Feature(int bit) { this.bit = bit; }
    public int get() { return bit; }
    /** Return true when this bit is set in a USBSID_getfeatures() result. */
    public boolean isSet(int features) { return features >= 0 && (features & bit) != 0; }
  }

  /** Clone chip request status, first reply byte of the clone commands. */
  public enum CloneStatus {
    CLONE_OK(0),  /* Applied and verified */
    CLONE_ERR_ARGS(1),  /* Invalid socket, SID, type or variant */
    CLONE_ERR_NOT_CLONE(2),  /* Socket holds a real, unknown or unsupported chip */
    CLONE_ERR_UNSUPPORTED(3),  /* Chip cannot do this type, SID, variant or action */
    CLONE_ERR_PROBE_MISMATCH(4),  /* Live probe found another chip than configured */
    CLONE_ERR_VERIFY(5),  /* Chip readback differs, previous type restored */
    CLONE_ERR_IO(6),  /* Chip sequence failed */
    CLONE_ERR_BUSY(7),  /* Bus busy or config awaits CONFIG_ACK, retry later */
    CLONE_ERR_NO_SOCKET(8),;  /* Socket or SID slot disabled or absent */

    private int status;
    private CloneStatus(int status) { this.status = status; }
    private static final Map<Integer, CloneStatus> lookup = Collections.unmodifiableMap(
      Arrays.asList(CloneStatus.values()).stream().collect(Collectors.toMap(CloneStatus::get, Function.identity())));
    public int get() { return status; }
    /** Return the status of a reply byte, null for an unknown value (e.g. 0xFF not selected). */
    public static CloneStatus getCloneStatus(byte status) { return lookup.get(status & 0xFF); }
  }

  /** Clone chip persistence of a SID type change, byte 4 of the CLONE_CAPS reply. */
  public enum ClonePersist {
    CLONE_PERSIST_VOLATILE(0),  /* Reverts on power cycle, no save */
    CLONE_PERSIST_AUTO(1),  /* Chip stores at once, board config saved with it */
    CLONE_PERSIST_EXPLICIT(2),;  /* Volatile until the chip save sequence runs */

    private int mode;
    private ClonePersist(int mode) { this.mode = mode; }
    private static final Map<Integer, ClonePersist> lookup = Collections.unmodifiableMap(
      Arrays.asList(ClonePersist.values()).stream().collect(Collectors.toMap(ClonePersist::get, Function.identity())));
    public int get() { return mode; }
    public static ClonePersist getClonePersist(int mode) { return lookup.get(mode); }
  }

  /** Flag bits in byte 5 of the CLONE_CAPS reply. */
  public enum CloneCapsFlags {
    CLONE_CAPF_SID_OK(0x01),  /* Chip supports this SID of the socket */
    CLONE_CAPF_FM_PER_SID(0x02),  /* FMOpl is selected per SID */
    CLONE_CAPF_FM_NOVERIFY(0x04),  /* FMOpl change cannot be read back */
    CLONE_CAPF_SET_TYPE(0x08),  /* SID type set is implemented */
    CLONE_CAPF_READ_TYPE(0x10),  /* SID type readback is implemented */
    CLONE_CAPF_SAVE(0x20),  /* Chip save sequence is implemented */
    CLONE_CAPF_RAW(0x40),  /* Raw config read and write are implemented */
    CLONE_CAPF_SKPICO_U64(0x80),;  /* SIDKick-pico runs Ultimate64 firmware, no FMOpl */

    private int flag;
    private CloneCapsFlags(int flag) { this.flag = flag; }
    public int get() { return flag; }
  }

  /** Reply of CLONE_SET_SIDTYPE. */
  public static class CloneResult {
    public final int status;  /* CloneStatus value, 0 on success */
    public final int type;  /* SIDType in a board config after the call */
    public final int variant;  /* Variant applied, 0 = chip default */
    public final boolean persisted;  /* Chip and board config stored the change */

    public CloneResult(int status, int type, int variant, boolean persisted) {
      this.status = status;
      this.type = type;
      this.variant = variant;
      this.persisted = persisted;
    }
    /** Return true when the change was applied and verified. */
    public boolean isOk() { return status == CloneStatus.CLONE_OK.get(); }
    /** Return the status as enum, null for an unknown value. */
    public CloneStatus getStatus() { return CloneStatus.getCloneStatus((byte)status); }
  }

  /** Reply of CLONE_CAPS, mask bit n = value n. */
  public static class CloneCaps {
    public final int chipType;  /* ChipType of the socket */
    public final int sidTypes;  /* SIDType mask: 0x04 8580, 0x08 6581, 0x10 FMOpl */
    public final int variants8580;  /* 8580 variant mask, bit 0 = chip default */
    public final int variants6581;  /* 6581 variant mask, bit 0 = chip default */
    public final int persistence;  /* ClonePersist value */
    public final int flags;  /* CloneCapsFlags bit mask */
    public final int status;  /* CloneStatus value, other fields are 0 unless OK */
    public final int variantsFMOpl;  /* FMOpl variant mask, bit 0 = chip default */

    /** Capabilities with an empty FMOpl variant mask. */
    public CloneCaps(int chipType, int sidTypes, int variants8580, int variants6581,
                     int persistence, int flags, int status) {
      this(chipType, sidTypes, variants8580, variants6581, persistence, flags, status, 0);
    }
    public CloneCaps(int chipType, int sidTypes, int variants8580, int variants6581,
                     int persistence, int flags, int status, int variantsFMOpl) {
      this.variantsFMOpl = variantsFMOpl;
      this.chipType = chipType;
      this.sidTypes = sidTypes;
      this.variants8580 = variants8580;
      this.variants6581 = variants6581;
      this.persistence = persistence;
      this.flags = flags;
      this.status = status;
    }
    /**
     * Parse a CLONE_CAPS reply.
     *
     * @param r reply bytes 0 to 7
     * @return parsed capabilities, null for a reply shorter than 8 bytes
     */
    public static CloneCaps fromReply(byte[] r) {
      if (r == null || r.length < CLONE_CAPS_LEN) return null;
      return new CloneCaps((r[0] & 0xFF), (r[1] & 0xFF), (r[2] & 0xFF), (r[3] & 0xFF),
        (r[4] & 0xFF), (r[5] & 0xFF), (r[6] & 0xFF), (r[7] & 0xFF));
    }
    /** Return true when the reply holds valid capabilities. */
    public boolean isOk() { return status == CloneStatus.CLONE_OK.get(); }
    /** Return true when the given CloneCapsFlags bit is set. */
    public boolean hasFlag(CloneCapsFlags flag) { return (flags & flag.get()) != 0; }
  }

}
