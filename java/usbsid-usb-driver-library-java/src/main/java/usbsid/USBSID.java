/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * USBSID.java (Java driver)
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

import java.text.MessageFormat;

// import javax.usb.UsbException;

// import java.io.ByteArrayOutputStream;
// import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import usbsid.Config.CLK;
import usbsid.Config.Cfg;
import usbsid.Config.CloneCaps;
import usbsid.Config.CloneResult;

// public class USBSID extends JAVAXDevice implements IUSBSID {
public class USBSID extends USBSIDDevice implements IUSBSID {

  /* When not directly developing for the driver, do NOT call
     System.setProperty("java.util.logging.SimpleFormatter.format", ...) here:
     SimpleFormatter.format is a JVM-wide property and any host application (e.g. the
     USBSID Configtool) configures its own format via logging.properties. Forcing a format
     in driver static init would override the host's format globally. The logger is
     identified by class name (usbsid.USBSIDDevice) so the host's format slot %3$s
     ("logger name") attributes driver messages to the driver namespace. */
  private static Logger logger = null;
  static {
    // System.setProperty("java.util.logging.SimpleFormatter.format",
    //             "[%1$tF %1$tT] [USBSID] [%4$s] %5$s %n");
    logger = Logger.getLogger(USBSIDDevice.class.getName());
  }

  private final byte ZERO = 0x0;

  private volatile boolean run_thread = false;
  private volatile byte[] ring_buffer;
  private volatile int ring_read, ring_write;
  private final int min_ring_diff = 16;
  private final int default_ring_diff = 64;
  private final int default_ring_diffwin = 64;
  private final int default_ring_size = 8192;  /* Init default buffer size */
  private final int default_ring_sizewin = 8192;  /* Init default buffer size */
  private final int rec = 4;  /* 4 bytes per cycled write */
  private final int cap = 61;  /* 61 bytes max in a cycled packet */
  private static int diff_size = 0;
  private static int ring_size = 0;

  private byte[] thread_buffer = new byte[64];
  private byte buffer_pos = 1;

  private volatile boolean flush_buffer = false;
  /* Drain tickets: callers raise drain_requested, the driver thread reports drain_done */
  private final AtomicLong drain_requested = new AtomicLong();
  private volatile long drain_done = 0;
  /* Ring reset tickets: drop queued writes, keep USB packets in flight */
  private final AtomicLong reset_requested = new AtomicLong();
  private volatile long reset_done = 0;
  /* Discard tickets: drop queued writes and USB packets in flight */
  private final AtomicLong discard_requested = new AtomicLong();
  private volatile long discard_done = 0;
  /* Ring write position at latest reset or discard request */
  private volatile int drop_upto = 0;
  /* Count of ring drops done by driver thread */
  private volatile long drop_count = 0;
  /* Result of latest USB discard by driver thread */
  private volatile boolean drop_usb_ok = true;

  /** Wait for driver thread to reset ring, in ms. */
  private static final int RESET_TIMEOUT_MS = 100;

  /** Reply wait of a SID register read in ms, libusb path only. */
  private static final int READ_TIMEOUT_MS = 1000;
  /** Wait for the driver thread to send all queued writes, in ns. */
  private static final long DRAIN_TIMEOUT_NS = 2000000000L;
  /** Wait for the last OUT transfer to complete, in ms. */
  private static final int WRITE_TIMEOUT_MS = 1000;

  /** Firmware version integer, -1 until read. */
  private int fwversion = -1;

  private static boolean clk_retrieved = false;
  private static int cpufrequency = CLK.DEFAULT.get();

  private long start_time = System.nanoTime();
  private long last_time;

  private void timeSync() {
    last_time = (System.nanoTime() - start_time);
  }

  private void RingBuffer(int size) {
    ring_read = ring_write = 0;
    ring_buffer = new byte[size];
  }
  private void put(byte item) {
    ring_buffer[ring_write] = item;
    ring_write = (ring_write + 1) % ring_buffer.length;
  }
  private byte get() {
    byte item = ring_buffer[ring_read];
    ring_read = (ring_read + 1) % ring_buffer.length;
    return item;
  }
  private int diff() {
    /* Bytes waiting in the ring, counted across wrap-around */
    return (ring_write - ring_read + ring_buffer.length) % ring_buffer.length;
  }

  private volatile Thread USBSID_Thread = null;

  private void USBSID_threadloop()
  {
    try {
      logger.info("[USBSID] Thread started");
      while (run_thread) {
        final long discard = discard_requested.get();
        final long reset = reset_requested.get();
        if (discard != discard_done || reset != reset_done) {
          USBSID_dropring(discard != discard_done);
          reset_done = reset;
          discard_done = discard;
        }
        final long ticket = drain_requested.get();
        if (ticket != drain_done) {
          USBSID_drainbuffer();
          if (!dropPending()) drain_done = ticket;  /* Else drop reports it */
        }
        if (flush_buffer) {
          USBSID_flushbuffer();
        }
        if ((ring_read != ring_write)) {
          if (diff() > diff_size) {
            USBSID_fillbuffer();
          }
        }
      }
      logger.info("[USBSID] Thread stopped");
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
  }

  /* True while a ring reset or discard waits for driver thread */
  private boolean dropPending()
  {
    return reset_requested.get() != reset_done || discard_requested.get() != discard_done;
  }

  /* Drop writes queued up to drop_upto, optionally USB packets in flight */
  private void USBSID_dropring(boolean usb)
  { /* Only call this from the Thread loop! */
    final int upto = drop_upto;
    final int skip = (upto - ring_read + ring_buffer.length) % ring_buffer.length;
    if (skip <= diff()) ring_read = upto;  /* Consumer side store only */
    buffer_pos = 1;
    Arrays.fill(thread_buffer, (byte)0);
    flush_buffer = false;
    if (usb) {
      drop_usb_ok = discardOut(RESET_TIMEOUT_MS);
      if (!drop_usb_ok) logger.warning("[USBSID] USB packets in flight not discarded");
    }
    drain_done = drain_requested.get();  /* Nothing left to drain */
    drop_count++;
  }

  /* Move one write of 4 bytes from the ring into a packet */
  private void USBSID_popwrite()
  { /* Only call this from the Thread loop! */
    for (int i = 0; i < rec; i++) {
      thread_buffer[buffer_pos++] = get(); // addr, data, cycles_hi, cycles_lo
    }
  }

  private void USBSID_flushbuffer()
  { /* Only call this from the Thread loop! */
    /* A flush is a deadline, all that waits in the ring goes into this packet.
       Clear the flag first, a flush raised during sending stays raised.
       More than one packet keeps the flag raised for a following loop. */
    flush_buffer = false;
    int waiting = diff();
    while (waiting >= rec && (buffer_pos + rec) <= cap) {
      USBSID_popwrite();
      waiting -= rec;
    }
    if (buffer_pos > rec) {
      USBSID_sendbuffer();
    }
    if (waiting >= rec) flush_buffer = true;
  }

  private void USBSID_drainbuffer()
  { /* Only call this from the Thread loop! */
    /* Send writes queued at entry, later writes do not extend the drain */
    int waiting = diff();
    while (waiting >= rec && !dropPending()) {
      USBSID_popwrite();
      waiting -= rec;
      if ((buffer_pos + rec) > cap) {
        USBSID_sendbuffer();
      }
    }
    if (buffer_pos > 1 && !dropPending()) {
      USBSID_sendbuffer();
    }
  }

  private void USBSID_sendbuffer()
  { /* Only call this from the Thread loop! */
    thread_buffer[0] = (byte)((Cmd.CYCLED_WRITE.get() << 6) | (buffer_pos - 1));
    buffer_pos = 1;
    final byte[] out_buffer = thread_buffer.clone();
    Arrays.fill(thread_buffer, (byte)0);
    /* Block on full USB queue: backpressure reaches ring and ringfree */
    if (!waitOutSlot(slot_cancel)) return;  /* Dropped by stop, reset or discard */
    tryAsyncWrite(out_buffer);  /* Failures count towards isDeviceLost() */
  }

  /* Stop an OUT slot wait of driver thread */
  private final BooleanSupplier slot_cancel = () -> !run_thread || dropPending();

  /* Ask the driver thread to send every queued write, wait until it did */
  private boolean USBSID_drainring()
  {
    return USBSID_drainring(System.nanoTime() + DRAIN_TIMEOUT_NS);
  }

  /* Like USBSID_drainring(), wait until a System.nanoTime() deadline */
  private boolean USBSID_drainring(long deadline)
  {
    final Thread thread = USBSID_Thread;
    if (!run_thread || thread == null) return true;
    final long ticket = drain_requested.incrementAndGet();
    while (drain_done < ticket) {
      if (!thread.isAlive() || System.nanoTime() > deadline) return false;
      LockSupport.parkNanos(20000L);
    }
    return true;
  }

  private void USBSID_fillbuffer()
  { /* Only call this from the Thread loop! */
    USBSID_popwrite();
    if (flush_buffer) {
      USBSID_flushbuffer();
    } else if ((buffer_pos + rec) > cap) {
      USBSID_sendbuffer();
    }
  }

  /* Allocate the ring and start a new driver thread */
  void USBSID_startthread(int ringsize, int diffsize)
  {
    ring_size = ringsize;
    diff_size = diffsize;
    RingBuffer(ring_size);
    buffer_pos = 1;
    flush_buffer = false;
    Arrays.fill(thread_buffer, (byte)0);
    drain_done = drain_requested.get();
    reset_done = reset_requested.get();
    discard_done = discard_requested.get();
    run_thread = true;
    final Thread thread = new Thread(this::USBSID_threadloop, "USBSID Thread");
    thread.setDaemon(true);
    USBSID_Thread = thread;
    thread.start();
  }

  /* Stop and join the driver thread, then drop all ring contents */
  void USBSID_stopthread()
    throws InterruptedException
  {
    run_thread = false;
    final Thread thread = USBSID_Thread;
    if (thread != null) thread.join();
    USBSID_Thread = null;
    ring_read = ring_write = 0;
    buffer_pos = 1;
    flush_buffer = false;
  }

  @Override
  public int USBSID_init(Integer...vars)
  {
    if (device != null && isOpen()) {
      logger.warning("[USBSID] Device is already open!");
      flush_buffer = true;
      return -1;
    }
    open_USBSID();
    if (isOpen()) {
      logger.info("[USBSID] USBSID-Pico opened");
      int ringsize = default_ring_size;
      int diffsize = default_ring_diff;
      if (vars.length > 0) {
        Integer rs = vars[0];
         /* 8192 bytes minimum, 65535 bytes maximum */
        ringsize = ((rs >= default_ring_size) && (rs <= 65535) ? rs : default_ring_size);
      }
      if (vars.length > 1) {
        Integer ds = vars[1];
        diffsize = ((ds >= min_ring_diff) ? ds : default_ring_diff);
      }
      fwversion = -1;  /* Board may differ from the last open */
      clk_retrieved = false;
      USBSID_startthread(ringsize, diffsize);
      logger.info(MessageFormat.format("[USBSID] Ring buffer size {0} with mininum head->tail distance {1}", ring_size, diff_size));
      timeSync();  // last_time = (System.nanoTime() - start_time);
      return 0;
    }
    return -1;
  }

  @Override
  public int USBSID_init()
  {
    if (isWinblows()) {
      ring_size = default_ring_sizewin;
      diff_size = default_ring_diffwin;
    } else {
      ring_size = default_ring_size;
      diff_size = default_ring_diff;
    }
    return USBSID_init(ring_size, diff_size);
  }

  @Override
  public int USBSID_init(String driver, int ringsize, int diffsize)
  {
    setdriver_USBSID(driver);
    return USBSID_init(ringsize, diffsize);
  }

  @Override
  public void USBSID_exit()
  {
    try {
      if (device == null || !isOpen()) {
        logger.warning("[USBSID] Device is not open!");
        return;
      }
      USBSID_stopthread();  /* Drops queued writes, see USBSID_flushring() */
      logger.info("[USBSID] Thread joined");
      close_USBSID();
      logger.info("[USBSID] USBSID-Pico closed");
      return;
    } catch (InterruptedException | NumberFormatException E) {
      logger.severe("[USBSID] Exception occured: " + E.getMessage() + E.getCause());
      E.printStackTrace();
      return;
    }
  }

  @Override
  public void USBSID_clkdwrite(byte addr, byte data, short cycles)
  {
    try {
      byte[] writebuffer = new byte[5];
      byte cycles_hi = (byte)((cycles >> 8) & (byte)0xff);
      byte cycles_lo = (byte)(cycles & (byte)0xff);
      writebuffer[0] = (byte)(Cmd.CYCLED_WRITE.get() << 6);
      writebuffer[1] = (byte)addr;
      writebuffer[2] = (byte)data;
      writebuffer[3] = (byte)cycles_hi;
      writebuffer[4] = (byte)cycles_lo;
      asyncWrite(writebuffer);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
      return;
    }
  }

  @Override
  public void USBSID_writeclkdbuffer(byte addr, byte data, short cycles)
  {
    if (ring_buffer == null) return;  /* Not initialised */
    /* cycles -= 1 Works for Coma Light 13 tune 4 (do this on the emulator side!) */
    byte cycles_hi = (byte)((cycles >> 8) & (byte)0xff);
    byte cycles_lo = (byte)(cycles & (byte)0xff);
    put(addr);
    put(data);
    put(cycles_hi);
    put(cycles_lo);
    /* logger.info("[W]$%02X:%02X {0}", (addr & 0xFF), (data & 0xFF), (cycles & 0xFFFF)); */
  }

  @Override
  public void USBSID_setflush()
  {
    try {
      flush_buffer = true;
      timeSync();
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
      return;
    }
  }

  /**
   * Send every write queued with USBSID_writeclkdbuffer() and wait until the
   * last USB transfer completes. Blocks up to about 3 s.
   *
   * @return true when all queued writes are sent, false without a running
   *         driver thread, on timeout, on a failed transfer or a lost device
   */
  @Override
  public boolean USBSID_flushring()
  {
    if (!run_thread) return false;
    final long errors = outErrorCount();
    final long drops = drop_count;
    if (!USBSID_drainring()) return false;
    if (!awaitWrites(WRITE_TIMEOUT_MS)) return false;
    return (outErrorCount() == errors) && (drop_count == drops) && !isDeviceLost();
  }

  /**
   * Like USBSID_flushring() with one time limit for sending and completion.
   *
   * @param timeout_ms time limit in ms, 1 or more
   * @return true when all queued writes are sent, false without a running
   *         driver thread, on timeout, on a failed transfer, a lost device or
   *         a reset or discard meanwhile
   */
  @Override
  public boolean USBSID_flushring(int timeout_ms)
  {
    if (!run_thread) return false;
    final long start = System.nanoTime();
    final long limit = TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeout_ms));
    final long errors = outErrorCount();
    final long drops = drop_count;
    if (!USBSID_drainring(start + limit)) return false;
    final long left = limit - (System.nanoTime() - start);
    if (!awaitWrites((int)Math.max(1L, TimeUnit.NANOSECONDS.toMillis(left)))) return false;
    return (outErrorCount() == errors) && (drop_count == drops) && !isDeviceLost();
  }

  /**
   * Drop all writes queued with USBSID_writeclkdbuffer() and all USB packets
   * waiting for transfer, without playing them. A packet on wire completes.
   * Driver thread does reset, no stale write is sent afterwards. Writes
   * queued during this call may be dropped too.
   *
   * @param timeout_ms wait for driver thread in ms, 1 or more
   * @return true when ring and USB queue are empty, false on timeout, a lost
   *         device or a failed USB abort
   */
  @Override
  public boolean USBSID_discard(int timeout_ms)
  {
    if (ring_buffer == null) return false;  /* Not initialised */
    final Thread thread = USBSID_Thread;
    if (!run_thread || thread == null || !thread.isAlive()) {
      /* No consumer: reset in place */
      ring_read = ring_write;
      buffer_pos = 1;
      Arrays.fill(thread_buffer, (byte)0);
      flush_buffer = false;
      return discardOut(Math.max(1, timeout_ms)) && !isDeviceLost();
    }
    final long drops = drop_count;
    if (!USBSID_awaitdrop(discard_requested, true, timeout_ms)) return false;
    return (drop_count != drops) && drop_usb_ok && !isDeviceLost();
  }

  /* Raise a reset or discard ticket, wait until driver thread did it */
  private boolean USBSID_awaitdrop(AtomicLong requested, boolean discard, int timeout_ms)
  {
    final Thread thread = USBSID_Thread;
    if (thread == null) return false;
    drop_upto = ring_write;
    final long ticket = requested.incrementAndGet();
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeout_ms));
    while ((discard ? discard_done : reset_done) < ticket) {
      if (!thread.isAlive() || System.nanoTime() > deadline) {
        logger.warning("[USBSID] Driver thread did not reset ring within " + timeout_ms + " ms");
        return false;
      }
      LockSupport.parkNanos(20000L);
    }
    return true;
  }

  /**
   * Free bytes in the ring buffer, 4 bytes per write. The ring has no overflow
   * protection, writes beyond this count overwrite unsent data.
   *
   * @return free bytes, 0 without a running driver thread
   */
  @Override
  public int USBSID_ringfree()
  {
    if (ring_buffer == null || !run_thread) return 0;
    return ring_buffer.length - 1 - diff();
  }

  /**
   * @return true when the device is unplugged or OUT transfers keep failing,
   *         close and reopen it in that case
   */
  @Override
  public boolean USBSID_isdevicelost()
  {
    return isDeviceLost();
  }

  /**
   * Drop all writes queued with USBSID_writeclkdbuffer() and a partly built
   * packet. USB packets already handed to transfer stay, see
   * USBSID_discard(). Driver thread does reset, wait up to 100 ms for it;
   * a later reset still drops only writes queued before this call.
   */
  @Override
  public void USBSID_resetringbuffer() {
    final Thread thread = USBSID_Thread;
    if (!run_thread || thread == null || !thread.isAlive()) {
      /* No consumer: reset in place */
      ring_read = ring_write;
      buffer_pos = 1;  /* drop the partly built packet too */
      flush_buffer = false;
      return;
    }
    USBSID_awaitdrop(reset_requested, false, RESET_TIMEOUT_MS);
  }

  @Override
  public void USBSID_sendconfigcommand(int command, Byte...args)
  {
    try {
      sendConfigCommand(command, args);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
  }

  @Override
  public byte[] USBSID_rwconfigcommand(int command, int len, Byte...args)
  {
    byte[] cfgread = null;
    try {
      cfgread = rwConfigCommand(command, len, args);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return cfgread;
  }

  @Override
  public void USBSID_reset(byte volume)
  {
    try {
      if (device == null || !isOpen()) {
        logger.warning("[USBSID] Device is not open!");
        return;
      }
      /* ISSUE: SKPICO WILL HAVE VOLUME AT 0 DUE TO NOT RESETTING FAST ENOUGH! */
      sendCommand(Cmd.RESET_SID.get(), (byte)0x0);
      if ((byte)volume == 0) sendCommand(Cmd.MUTE.get());
      if ((byte)volume > 0) sendCommand(Cmd.UNMUTE.get());
      timeSync();
    } catch (Exception E) {
      logger.severe("[USBSID] Exception occured: " + E);
      E.printStackTrace();
      return;
    }
  }
  @Override
  public void USBSID_resetallregisters()
  {
    try {
      if (device == null || !isOpen()) {
        logger.warning("[USBSID] Device is not open!");
        return;
      }
      sendCommand(Cmd.RESET_SID.get(), (byte)0x1);
      timeSync();
    } catch (Exception E) {
      logger.severe("[USBSID] Exception occured: " + E);
      E.printStackTrace();
      return;
    }
  }

  @Override
  public void USBSID_setclock(double CpuClock)
  {
    if (CLK.getCLK((int)CpuClock) == null) {
      logger.warning("[USBSID] Unknown clock rate ignored: " + (int)CpuClock);
      return;
    }
    try {
      if (!clk_retrieved || cpufrequency == CLK.DEFAULT.get()) {
        byte[] clock = rwConfigCommand(Cfg.GET_CLOCK.get(), 1);
        cpufrequency = CLK.IDclk((int)clock[0]);
        clk_retrieved = true;
      }
      /* logger.info("[USBSID] Clock change requested: %.02f", CpuClock); */
      if ((int)CpuClock != cpufrequency) {
        cpufrequency = (int)CpuClock;
        logger.info(MessageFormat.format("[USBSID] Clock change requested: {0}", cpufrequency));
        byte freq = 0;
        freq = (byte)CLK.clkID(CLK.getCLK(cpufrequency));
        sendConfigCommand(Cfg.SET_CLOCK.get(), freq);
      } else {
        logger.info(MessageFormat.format("[USBSID] Clock not changed, already at: {0}", cpufrequency));
        flush_buffer = true;
        timeSync();
      }
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
      return;
    }
  }

  @Override
  public int USBSID_setstereo(int stereo)
  {
    try {
      sendConfigCommand(Cfg.SET_AUDIO.get(), (byte)stereo);
      return stereo;
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return -1;
  }

  @Override
  public byte[] USBSID_getsocketconfig()
  {
    byte[] socketcfg = null;
    try {
      socketcfg = rwConfigCommand(Cfg.READ_SOCKETCFG.get(), 12);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return socketcfg;
  }

  @Override
  public int[] USBSID_parsesocketconfig(byte[] socketcfg)
  {
    assert socketcfg[0] == Cfg.READ_SOCKETCFG.get();
    assert (byte)socketcfg[1] == (byte)0x7F;
    assert (byte)socketcfg[11] == (byte)0xFF;

    int socketone_en = (socketcfg[2] >> 4);
    int socketone_dual = (socketcfg[2] & 0xF);
    int socketone_chiptype = socketcfg[3];
    int socketone_sidone = (socketcfg[4] >> 4);
    int socketone_sidtwo = (socketcfg[4] & 0xF);

    int sockettwo_en = (socketcfg[5] >> 4);
    int sockettwo_dual = (socketcfg[5] & 0xF);
    int sockettwo_chiptype = socketcfg[6];
    int sockettwo_sidone = (socketcfg[7] >> 4);
    int sockettwo_sidtwo = (socketcfg[7] & 0xF);

    int socketone_s1_id = (socketcfg[8] >> 4);
    int socketone_s2_id = (socketcfg[8] & 0xF);
    int sockettwo_s1_id = (socketcfg[9] >> 4);
    int sockettwo_s2_id = (socketcfg[9] & 0xF);

    int mirrored = (socketcfg[10] & 1);
    int flipped  = ((socketcfg[10] >> 1) & 1);
    int mixed    = ((socketcfg[10] >> 2) & 1);

    int socketone_numsids = ((socketone_en == 1) ? (socketone_dual == 1) ? 2 : 1 : 0);
    int sockettwo_numsids = ((sockettwo_en == 1) ? (sockettwo_dual == 1) ? 2 : 1 : 0);
    int numsids = (socketone_numsids + sockettwo_numsids);

    final int[] parsed = {
      socketone_en, socketone_dual, /* 0, 1 */
      socketone_chiptype, socketone_sidone, socketone_sidtwo, /* 2, 3, 4 */
      sockettwo_en, sockettwo_dual, /* 5, 6 */
      sockettwo_chiptype, sockettwo_sidone, sockettwo_sidtwo, /* 7, 8, 9 */
      socketone_numsids, sockettwo_numsids, numsids, /* 10, 11, 12 */
      mirrored, flipped, mixed /* 13, 14, 15 */
    };
    return parsed;
  }

  @Override
  public int USBSID_getsocketsidtype(int socket, int sidno, byte[] socketcfg)
  {
    assert socketcfg[0] == Cfg.READ_SOCKETCFG.get();
    assert (byte)socketcfg[1] == (byte)0x7F;
    assert (byte)socketcfg[11] == (byte)0xFF;

    int socketone_sidone = (socketcfg[4] >> 4);
    int socketone_sidtwo = (socketcfg[4] & 0xF);
    int sockettwo_sidone = (socketcfg[7] >> 4);
    int sockettwo_sidtwo = (socketcfg[7] & 0xF);

    switch (socket) {
      case 1:
        return ((sidno == 1) ? socketone_sidone : socketone_sidtwo);
      case 2:
        return ((sidno == 1) ? sockettwo_sidone : sockettwo_sidtwo);
    }

    return 0;
  }

  @Override
  public int USBSID_sidtypebysidno(int sidno, byte[] socketcfg)
  {
    final int[] parsedcfg = USBSID_parsesocketconfig(socketcfg);
    int socketone_en = parsedcfg[0];
    int socketone_sidone = parsedcfg[3];
    int socketone_sidtwo = parsedcfg[4];
    int sockettwo_en = parsedcfg[5];
    int sockettwo_sidone = parsedcfg[8];
    int sockettwo_sidtwo = parsedcfg[9];
    int socketone_numsids = parsedcfg[10];
    int sockettwo_numsids = parsedcfg[11];
    int numsids = parsedcfg[12];


    int configs[][] = {
       /* 0 Single one */
      {socketone_sidone},
       /* 1 Single two */
      {sockettwo_sidone},
      /* 2 Dual (one + two) */
      {socketone_sidone, sockettwo_sidone},
      /* 3 Dual one */
      {socketone_sidone, socketone_sidtwo},
      /* 4 Dual two */
      {sockettwo_sidone, sockettwo_sidtwo},
      /* 5 Tripe one (dual one, single two) */
      {socketone_sidone, socketone_sidtwo, sockettwo_sidone},
      /* 6 Tripe two (single one, dual two) */
      {socketone_sidone, sockettwo_sidone, sockettwo_sidtwo},
      /* 7 Quad */
      {socketone_sidone, socketone_sidtwo, sockettwo_sidone, sockettwo_sidtwo},
    };

    int sidtypes[] = null;
    switch (numsids) {
      case 1:
        sidtypes =
          ((socketone_en == 1) ? configs[0] : (sockettwo_en == 1) ? configs[1] : null);
        break;
      case 2:
        sidtypes =
          ((socketone_en == 1 && socketone_numsids == 1)
              && (sockettwo_en == 1 && sockettwo_numsids == 1)
            ? configs[2]
            : (socketone_en == 1 && socketone_numsids == 2)
            ? configs[3]
            : (sockettwo_en == 1 && sockettwo_numsids == 2)
            ? configs[4]
            : null);
        break;
      case 3:
        sidtypes =
          ((socketone_en == 1 && socketone_numsids == 2)
            ? configs[5]
            : (sockettwo_en == 1 && sockettwo_numsids == 2)
            ? configs[6]
            : null);
        break;
      case 4:
        sidtypes = configs[7];
        break;
      default:
        sidtypes = null;
    };

    return sidtypes[sidno];
  }

  @Override
  public int USBSID_getnumsids()
  {
    int numsids = 0;
    try {
      byte[] r = rwConfigCommand(Cfg.READ_NUMSIDS.get(), 1);
      numsids = (int)r[0];
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return numsids;
  }

  @Override
  public String USBSID_getpcbversion()
  {
    String pcbversion = "0.0";
    try {
      byte[] result = rwConfigCommand(Cfg.US_PCB_VERSION.get(), 64);
      int length = (int)result[1];
      byte[] bytes = Arrays.copyOfRange(result, 2, (2+length));
      pcbversion = new String(bytes);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return pcbversion;
  }

  @Override
  public String USBSID_getfwversion()
  {
    String fwversion = "v0.0.0-ALPHA.19700101";
    try {
      byte[] result = rwConfigCommand(Cfg.USBSID_VERSION.get(), 64);
      int length = (int)result[1];
      byte[] bytes = Arrays.copyOfRange(result, 2, (2+length));
      fwversion = new String(bytes);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return fwversion;
  }

  /**
   * Read one SID register with a plain READ packet.
   * Send all queued ring buffer writes first to keep the write order.
   * The reply wait is 1 s. The javax.usb path cancels a timed out transfer in
   * slices of its org.usb4java.javax.timeout property (default 5 s), a call
   * returns after up to one extra slice.
   * A board with an unacknowledged config (v1.5+ PCB) does not answer reads.
   *
   * @param addr register address, 0 to 255, SID local addressing
   * @return register value 0 to 255, -1 on invalid address, closed device,
   *         failed send, timeout or exception
   */
  @Override
  public int USBSID_read(int addr)
  {
    if (addr < 0 || addr > 0xFF) return -1;
    try {
      if (device == null || !isOpen()) return -1;
      if (!USBSID_drainring()) {
        logger.warning("[USBSID] Ring buffer not drained, read skipped");
        return -1;
      }
      byte[] message = new byte[3];
      message[0] = (byte)(Cmd.READ.get() << 6);
      message[1] = (byte)addr;
      message[2] = ZERO;
      byte[] r = syncRead(message, 1, READ_TIMEOUT_MS);
      if (r == null || r.length < 1) return -1;
      return (r[0] & 0xFF);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return -1;
  }

  /**
   * Read the compiled firmware feature bits with US_FEATURES.
   *
   * @return Config.Feature bit mask 0 to 255, -1 on short reply or exception
   */
  @Override
  public int USBSID_getfeatures()
  {
    try {
      byte[] r = rwConfigCommand(Cfg.US_FEATURES.get(), 1);
      if (r == null || r.length < 1) return -1;
      return (r[0] & 0xFF);
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return -1;
  }

  /**
   * Parse the reply of USBSID_VERSION with byte 2 set.
   * New firmware replies one byte, old firmware the version string reply
   * {0x80, length, chars}. A string reply never reports batch read support.
   *
   * @param reply received bytes
   * @return version integer (81 = 0.8.1), 0 for a string without digits,
   *         -1 for an empty reply
   */
  static int parseFwVersion(byte[] reply)
  {
    if (reply == null || reply.length < 1) return -1;
    final int got = reply.length;
    final int first = (reply[0] & 0xFF);
    final int length = (got > 1) ? (reply[1] & 0xFF) : 0;
    if (got > 1 || (first == (Cfg.USBSID_VERSION.get() & 0xFF) && length != 0)) {
      int version = 0;
      final int chars = (got > 2) ? Math.min(length, got - 2) : 0;
      for (int i = 0; i < chars; i++) {
        final int c = (reply[2 + i] & 0xFF);
        if (c >= '0' && c <= '9') version = version * 10 + (c - '0');
        else if (c != '.') break;  /* Stop at a suffix such as "-rc1" */
      }
      return (version < Config.FW_VERSION_BATCH_READ) ? version : 0;
    }
    return first;
  }

  /**
   * Read the firmware version integer once per open.
   *
   * @return version integer (81 = 0.8.1), -1 on closed device or failure
   */
  @Override
  public int USBSID_getfwversionint()
  {
    try {
      if (device == null || !isOpen()) return -1;
      if (fwversion >= 0) return fwversion;
      fwversion = parseFwVersion(rwConfigCommandActual(Cfg.USBSID_VERSION.get(), 64,
        READ_TIMEOUT_MS, (byte)1));
      return fwversion;
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return -1;
  }

  /* Batch READ packet: header with register count, then the registers */
  static byte[] batchReadPacket(int[] regs)
  {
    final byte[] message = new byte[regs.length + 1];
    message[0] = (byte)((Cmd.READ.get() << 6) | regs.length);
    for (int i = 0; i < regs.length; i++) message[i + 1] = (byte)regs[i];
    return message;
  }

  /* Return true for 1 to MAX_BATCH_READ register addresses of 0 to 255 */
  static boolean validBatch(int[] regs)
  {
    if (regs == null || regs.length < 1 || regs.length > Config.MAX_BATCH_READ) return false;
    for (int reg : regs) {
      if (reg < 0 || reg > 0xFF) return false;
    }
    return true;
  }

  /**
   * Read up to 63 registers in one round trip with a batch READ packet.
   * Send all queued ring buffer writes first to keep the write order.
   * Firmware below 0.8.1 gets single reads, a short reply is completed with
   * single reads.
   *
   * @param regs 1 to 63 register addresses, 0 to 255, SID local addressing
   * @return one value 0 to 255 per register in the given order, null on invalid
   *         argument, closed device or failed read
   */
  @Override
  public int[] USBSID_readmulti(int[] regs)
  {
    if (!validBatch(regs)) return null;
    try {
      if (device == null || !isOpen()) return null;
      if (!USBSID_drainring()) {
        logger.warning("[USBSID] Ring buffer not drained, read skipped");
        return null;
      }
      final int[] values = new int[regs.length];
      int got = 0;
      if (USBSID_getfwversionint() >= Config.FW_VERSION_BATCH_READ) {
        final byte[] r = syncReadActual(batchReadPacket(regs), regs.length, READ_TIMEOUT_MS);
        if (r == null || r.length < 1) return null;
        for (; got < r.length && got < regs.length; got++) values[got] = (r[got] & 0xFF);
      }
      for (; got < regs.length; got++) {
        values[got] = USBSID_read(regs[got]);
        if (values[got] < 0) return null;
      }
      return values;
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return null;
  }

  /** Reply wait of CLONE_SET_SIDTYPE in ms, the board blocks up to 5 s. */
  private static final int CLONE_SET_TIMEOUT_MS = 10000;
  /** Reply wait of CLONE_SYNC in ms, chip sequences and saves run before the reply. */
  private static final int CLONE_SYNC_TIMEOUT_MS = 30000;
  /** Reply wait of CLONE_CAPS in ms. */
  private static final int CLONE_CAPS_TIMEOUT_MS = 2000;

  /**
   * Request a SID type on a clone chip SID with CLONE_SET_SIDTYPE.
   * Board config is unchanged unless the result status is CLONE_OK.
   *
   * @param socket socket 1 or 2
   * @param sid SID 1 or 2 of the socket
   * @param type SIDType, 2 = 8580, 3 = 6581, 4 = FMOpl
   * @param variant chip variant, 0 = chip default
   * @return reply bytes, null on invalid argument, short reply or exception
   */
  @Override
  public CloneResult USBSID_clonesetsidtype(int socket, int sid, int type, int variant)
  {
    if (socket < 1 || socket > 2 || sid < 1 || sid > 2) return null;
    try {
      byte[] r = rwConfigCommandActual(Cfg.CLONE_SET_SIDTYPE.get(), 4, CLONE_SET_TIMEOUT_MS,
        (byte)socket, (byte)sid, (byte)type, (byte)variant);
      if (r == null || r.length < 4) return null;
      return new CloneResult((r[0] & 0xFF), (r[1] & 0xFF), (r[2] & 0xFF), (r[3] != 0));
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return null;
  }

  /**
   * Push SID types of the board to its clone chips with CLONE_SYNC.
   *
   * @param socketMask bit 0 socket 1, bit 1 socket 2, 0 = both
   * @return 4 CloneStatus values {S1 SID1, S1 SID2, S2 SID1, S2 SID2},
   *         0xFF = socket not selected, null on short reply or exception
   */
  @Override
  public int[] USBSID_clonesync(int socketMask)
  {
    try {
      byte[] r = rwConfigCommandActual(Cfg.CLONE_SYNC.get(), 4, CLONE_SYNC_TIMEOUT_MS,
        (byte)socketMask);
      if (r == null || r.length < 4) return null;
      int[] status = new int[4];
      for (int i = 0; i < 4; i++) status[i] = (r[i] & 0xFF);
      return status;
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return null;
  }

  /**
   * Read the clone capabilities of one SID with CLONE_CAPS.
   *
   * @param socket socket 1 or 2
   * @param sid SID 1 or 2 of the socket
   * @return reply bytes, null on invalid argument, short reply or exception
   */
  @Override
  public CloneCaps USBSID_clonegetcaps(int socket, int sid)
  {
    if (socket < 1 || socket > 2 || sid < 1 || sid > 2) return null;
    try {
      return CloneCaps.fromReply(rwConfigCommandActual(Cfg.CLONE_CAPS.get(),
        Config.CLONE_CAPS_LEN, CLONE_CAPS_TIMEOUT_MS, (byte)socket, (byte)sid));
    } catch (Exception E) {
      logger.severe("[USBSID] Unhandled exception occured: " + E);
      E.printStackTrace();
    }
    return null;
  }

  /* Duration of a cycle count at a clock rate, cycles is unsigned 0 to 65535 */
  static long cyclesToNanos(short cycles, int frequency)
  {
    return (long)((cycles & 0xFFFF) * (1.0e9 / frequency));
  }

  /**
   * Wait for a number of SID clock cycles, counted from the previous delay.
   *
   * @param cycles 0 to 65535, the short is read as unsigned
   */
  @Override
  public void USBSID_delay(short cycles)
  {
    long now = (System.nanoTime() - start_time);
    long duration = cyclesToNanos(cycles, cpufrequency);
    long target_time = (last_time + duration);
    long target_delta = (target_time - now);

    /* logger.info("[CYC]%04d [DUR]%06d [NS]%06d [NOW]%06d [LT]%06d [TT]%06d [TD]%06d [CPU]{0}",
       (cycles & 0xFFFF),
       (duration & 0xFFFFFFFFL), delayNs,
       (now & 0xFFFFFFFFL), (last_time & 0xFFFFFFFFL),
       (target_time & 0xFFFFFFFFL), target_delta); */

    nsleep(target_delta);
    last_time = target_time;
  }

  private void nsleep(long delayNs) {
    long start = System.nanoTime();
    long end = 0;
    do {
      end = System.nanoTime();
      /* logger.info("{0} {0} {0}", start, end, delayNs); */
    } while (start + delayNs >= end);
  }

}
