/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * DriverLogicTest.java (Java driver)
 * This file is part of USBSID-Pico-driver (https://github.com/LouDnl/USBSID-Pico-driver)
 * File author: LouD
 *
 * USBSID-Pico-driver
 * Copyright (C) 2026  LouD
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

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Driver logic tests, no board needed: packets go to a test sink, no USB call.
 */
public class DriverLogicTest
{
  private final List<byte[]> sent = new CopyOnWriteArrayList<byte[]>();
  private USBSID driver = null;

  private USBSID start()
  {
    sent.clear();
    USBSIDDevice.us_testSink = packet -> sent.add(packet);
    USBSIDDevice.resetLinkState();
    driver = new USBSID();
    driver.USBSID_startthread(8192, 64);
    return driver;
  }

  @AfterMethod
  public void stop() throws InterruptedException
  {
    if (driver != null) driver.USBSID_stopthread();
    driver = null;
    USBSIDDevice.discardOut(1);
    USBSIDDevice.us_testCompletion = null;
    USBSIDDevice.us_testSink = null;
    USBSIDDevice.setMaxInflightMs(USBSIDDevice.DEFAULT_MAX_INFLIGHT_MS);
    USBSIDDevice.resetLinkState();
  }

  /* Hold test sink packets in flight until released */
  private AtomicBoolean holdInflight()
  {
    final AtomicBoolean released = new AtomicBoolean(false);
    USBSIDDevice.us_testCompletion = packet -> released::get;
    return released;
  }

  /* Wait until sent packet count stays unchanged for 50 ms */
  private int settledSent() throws InterruptedException
  {
    int last = -1;
    final long deadline = System.nanoTime() + 2000000000L;
    while (System.nanoTime() < deadline) {
      final int now = sent.size();
      if (now == last) return now;
      last = now;
      Thread.sleep(50);
    }
    return sent.size();
  }

  private static void queueCycles(USBSID usbsid, int first, int count, int cycles)
  {
    for (int i = first; i < first + count; i++) {
      usbsid.USBSID_writeclkdbuffer((byte)(i & 0x1F), (byte)i, (short)cycles);
    }
  }

  private static void queue(USBSID usbsid, int first, int count)
  {
    for (int i = first; i < first + count; i++) {
      usbsid.USBSID_writeclkdbuffer((byte)(i & 0x1F), (byte)i, (short)(0x8000 + i));
    }
  }

  /* Check header bytes and return the data bytes of all writes in send order */
  private List<Integer> values()
  {
    final List<Integer> values = new ArrayList<Integer>();
    for (byte[] packet : sent) {
      final int bytes = packet[0] & 0x3F;
      assertEquals(packet[0] & 0xC0, 0x80);
      assertTrue(bytes >= 4 && bytes <= 60 && (bytes % 4) == 0);
      for (int i = 1; i <= bytes; i += 4) values.add(packet[i + 1] & 0xFF);
    }
    return values;
  }

  /* Data bytes of count writes, wrapping at 256 */
  private static List<Integer> byteSequence(int count)
  {
    final List<Integer> values = new ArrayList<Integer>();
    for (int i = 0; i < count; i++) values.add(i & 0xFF);
    return values;
  }

  private static List<Integer> sequence(int count)
  {
    final List<Integer> values = new ArrayList<Integer>();
    for (int i = 0; i < count; i++) values.add(i);
    return values;
  }

  @Test
  public void flushringSendsDataBelowDiffSize()
  {
    final USBSID usbsid = start();
    queue(usbsid, 0, 3);
    assertTrue(usbsid.USBSID_flushring());
    assertEquals(values(), sequence(3));
    assertEquals(sent.get(0)[3] & 0xFF, 0x80);  /* cycles high byte */
    assertEquals(usbsid.USBSID_ringfree(), 8191);
  }

  @Test
  public void flushringKeepsOrderOverManyPackets()
  {
    final USBSID usbsid = start();
    for (int round = 0; round < 50; round++) {
      sent.clear();
      queue(usbsid, 0, 200);
      assertTrue(usbsid.USBSID_flushring());
      assertEquals(values(), sequence(200));
    }
  }

  @Test
  public void setflushSendsDataBelowDiffSize() throws InterruptedException
  {
    final USBSID usbsid = start();
    queue(usbsid, 0, 3);
    usbsid.USBSID_setflush();
    final long deadline = System.nanoTime() + 2000000000L;
    while (sent.isEmpty() && System.nanoTime() < deadline) Thread.sleep(1);
    assertEquals(values(), sequence(3));
  }

  @Test
  public void threadRestartsAfterStop() throws InterruptedException
  {
    final USBSID usbsid = start();
    usbsid.USBSID_stopthread();
    assertFalse(usbsid.USBSID_flushring());
    assertEquals(usbsid.USBSID_ringfree(), 0);
    usbsid.USBSID_startthread(8192, 64);
    queue(usbsid, 0, 20);
    assertTrue(usbsid.USBSID_flushring());
    assertEquals(values(), sequence(20));
  }

  @Test
  public void packetCyclesSumsWriteDelays()
  {
    assertEquals(USBSIDDevice.packetCycles(new byte[]{(byte)0x88, 0, 0, 0x01, 0x00, 1, 1, (byte)0xFF, (byte)0xFF}),
      0x100 + 0xFFFF);
    assertEquals(USBSIDDevice.packetCycles(new byte[]{(byte)0x84, 0, 0, 0, 10, 1, 1, 1, 1}), 10);
    assertEquals(USBSIDDevice.packetCycles(new byte[]{(byte)0xCE, 1, 0}), 0);
    assertEquals(USBSIDDevice.packetCycles(new byte[0]), 0);
    assertEquals(USBSIDDevice.packetCycles(null), 0);
  }

  @Test
  public void inflightLimitBlocksDriverThread() throws InterruptedException
  {
    final USBSID usbsid = start();
    final AtomicBoolean released = holdInflight();
    /* 15 writes x 100 cycles = 1500 cycles per packet, 30 ms = 20 packets */
    queueCycles(usbsid, 0, 600, 100);
    usbsid.USBSID_setflush();
    assertEquals(settledSent(), 20);
    assertEquals(USBSIDDevice.inflightCount(), 20);
    assertTrue(usbsid.USBSID_ringfree() < 8191);  /* Backpressure shows in ring */
    released.set(true);
    assertTrue(usbsid.USBSID_flushring());
    assertEquals(values(), byteSequence(600));
    assertEquals(USBSIDDevice.inflightCount(), 0);
  }

  @Test
  public void inflightLimitKeepsMinimumPackets() throws InterruptedException
  {
    final USBSID usbsid = start();
    holdInflight();
    USBSIDDevice.setMaxInflightMs(0);
    queueCycles(usbsid, 0, 150, 100);
    usbsid.USBSID_setflush();
    assertEquals(settledSent(), USBSIDDevice.MIN_INFLIGHT_PACKETS);
  }

  @Test
  public void flushringTimesOutOnStuckUsb() throws InterruptedException
  {
    final USBSID usbsid = start();
    holdInflight();
    queueCycles(usbsid, 0, 600, 100);
    final long start = System.nanoTime();
    assertFalse(usbsid.USBSID_flushring(50));
    assertTrue(System.nanoTime() - start < 1000000000L);
  }

  @Test
  public void discardDropsRingAndInflight() throws InterruptedException
  {
    final USBSID usbsid = start();
    final AtomicBoolean released = holdInflight();
    queueCycles(usbsid, 0, 600, 100);
    usbsid.USBSID_setflush();
    assertEquals(settledSent(), 20);
    final long start = System.nanoTime();
    assertTrue(usbsid.USBSID_discard(100));
    assertTrue(System.nanoTime() - start < 100000000L);
    assertEquals(usbsid.USBSID_ringfree(), 8191);
    assertEquals(USBSIDDevice.inflightCount(), 0);
    assertEquals(settledSent(), 20);  /* No stale write after discard */
    released.set(true);
    sent.clear();
    queue(usbsid, 0, 40);
    assertTrue(usbsid.USBSID_flushring());
    assertEquals(values(), sequence(40));
  }

  @Test
  public void discardWithoutThreadResetsInPlace() throws InterruptedException
  {
    final USBSID usbsid = start();
    usbsid.USBSID_stopthread();
    queue(usbsid, 0, 3);
    assertTrue(usbsid.USBSID_discard(10));
    assertFalse(new USBSID().USBSID_discard(10));  /* Not initialised */
  }

  @Test
  public void resetringbufferSendsNoStaleWrites() throws InterruptedException
  {
    final USBSID usbsid = start();
    for (int round = 0; round < 200; round++) {
      queue(usbsid, 0, 7);  /* Ring index ends off zero */
      assertTrue(usbsid.USBSID_flushring());
      sent.clear();
      usbsid.USBSID_resetringbuffer();
      assertEquals(usbsid.USBSID_ringfree(), 8191);
      assertTrue(sent.isEmpty());
    }
    queue(usbsid, 0, 3);  /* Below diff size: stays queued */
    usbsid.USBSID_resetringbuffer();
    assertTrue(usbsid.USBSID_flushring());
    assertTrue(sent.isEmpty());
    assertEquals(usbsid.USBSID_ringfree(), 8191);
  }

  @Test
  public void writeBeforeInitIsIgnored()
  {
    new USBSID().USBSID_writeclkdbuffer((byte)0, (byte)0, (short)1);
  }

  @Test
  public void deviceLostAfterThreeFailures()
  {
    USBSIDDevice.resetLinkState();
    USBSIDDevice.noteOutError(false);
    USBSIDDevice.noteOutError(false);
    USBSIDDevice.noteOutOk();
    USBSIDDevice.noteOutError(false);
    assertFalse(USBSIDDevice.isDeviceLost());
    USBSIDDevice.noteOutError(false);
    USBSIDDevice.noteOutError(false);
    assertTrue(USBSIDDevice.isDeviceLost());
    USBSIDDevice.resetLinkState();
    USBSIDDevice.noteOutError(true);
    assertTrue(USBSIDDevice.isDeviceLost());
  }

  @Test
  public void delayCyclesAreUnsigned()
  {
    assertEquals(USBSID.cyclesToNanos((short)0xFFFF, 1000000), 65535000L);
    assertEquals(USBSID.cyclesToNanos((short)0x8000, 1000000), 32768000L);
    assertEquals(USBSID.cyclesToNanos((short)19656, 985248), 19950306L);
  }

  @Test
  public void cloneCapsReply()
  {
    final Config.CloneCaps caps = Config.CloneCaps.fromReply(
      new byte[]{2, 0x0C, 0x01, 0x03, 2, (byte)0x81, 0, (byte)0x83});
    assertEquals(caps.chipType, 2);
    assertEquals(caps.flags, 0x81);
    assertEquals(caps.variantsFMOpl, 0x83);
    assertTrue(caps.isOk());
    assertTrue(caps.hasFlag(Config.CloneCapsFlags.CLONE_CAPF_SKPICO_U64));
    assertFalse(caps.hasFlag(Config.CloneCapsFlags.CLONE_CAPF_RAW));
    assertEquals(new Config.CloneCaps(1, 2, 3, 4, 0, 0, 0).variantsFMOpl, 0);
    assertNull(Config.CloneCaps.fromReply(new byte[7]));
    assertNull(Config.CloneCaps.fromReply(null));
  }

  @Test
  public void firmwareVersionReply()
  {
    assertEquals(USBSID.parseFwVersion(new byte[]{91}), 91);
    assertEquals(USBSID.parseFwVersion(new byte[]{(byte)0x80}), 128);
    assertEquals(USBSID.parseFwVersion(new byte[]{(byte)0x80, 5, '0', '.', '7', '.', '1'}), 71);
    assertEquals(USBSID.parseFwVersion(new byte[]{(byte)0x80, 5, '0', '.', '9', '.', '1'}), 0);
    assertEquals(USBSID.parseFwVersion(new byte[0]), -1);
    assertEquals(USBSID.parseFwVersion(null), -1);
  }

  @Test
  public void batchReadPacket()
  {
    assertEquals(USBSID.batchReadPacket(new int[]{0x19, 0xFB}), new byte[]{0x42, 0x19, (byte)0xFB});
    assertTrue(USBSID.validBatch(new int[63]));
    assertFalse(USBSID.validBatch(new int[64]));
    assertFalse(USBSID.validBatch(new int[0]));
    assertFalse(USBSID.validBatch(new int[]{256}));
    assertNull(new USBSID().USBSID_readmulti(new int[]{0x1B}));
  }

  private static byte[] socketConfig(String hex)
  {
    final String[] part = hex.split(" ");
    final byte[] r = new byte[part.length];
    for (int i = 0; i < part.length; i++) r[i] = (byte)Integer.parseInt(part[i], 16);
    return r;
  }

  /* Layout name, socket config, SID type at $00, $20, $40 and $60 */
  @DataProvider
  private Object[][] socketLayouts()
  {
    return new Object[][]{
      {"single socket one", "37 7F 10 00 31 00 00 11 F0 FF 00 FF", new int[]{3, 1, 1, 1}},
      {"single socket two", "37 7F 00 00 11 10 00 21 FF F0 00 FF", new int[]{2, 1, 1, 1}},
      {"dual both", "37 7F 10 00 31 10 00 21 F0 F1 00 FF", new int[]{3, 2, 1, 1}},
      {"dual both flipped", "37 7F 10 00 31 10 00 21 F1 F0 02 FF", new int[]{2, 3, 1, 1}},
      {"dual both hotflipped, flip bit clear", "37 7F 10 00 31 10 00 21 F1 F0 00 FF", new int[]{2, 3, 1, 1}},
      {"dual socket one", "37 7F 11 02 23 00 01 11 10 FF 00 FF", new int[]{2, 3, 1, 1}},
      {"dual socket two", "37 7F 00 00 11 11 04 32 FF 10 00 FF", new int[]{3, 2, 1, 1}},
      {"triple, dual socket one", "37 7F 11 04 32 10 00 21 10 F2 00 FF", new int[]{3, 2, 2, 1}},
      {"triple, dual socket two", "37 7F 10 00 31 11 02 24 F0 21 00 FF", new int[]{3, 2, 4, 1}},
      {"quad", "37 7F 11 02 32 11 02 23 10 32 00 FF", new int[]{3, 2, 2, 3}},
      {"quad flipped", "37 7F 11 02 32 11 02 23 32 10 02 FF", new int[]{2, 3, 3, 2}},
      {"quad mixed", "37 7F 11 02 32 11 02 23 30 21 04 FF", new int[]{3, 2, 3, 2}},
      {"quad flipped and mixed", "37 7F 11 02 32 11 02 23 31 20 06 FF", new int[]{2, 3, 3, 2}},
      {"mirrored", "37 7F 10 00 31 10 00 21 F0 F1 01 FF", new int[]{3, 1, 1, 1}},
      {"mirrored, flipped ids", "37 7F 10 00 31 10 00 21 F1 F0 03 FF", new int[]{3, 1, 1, 1}},
      {"mirrored dual", "37 7F 11 02 32 11 02 23 10 32 01 FF", new int[]{3, 2, 1, 1}},
      {"no ids", "37 7F 10 00 31 10 00 21 00 00 00 FF", new int[]{3, 2, 1, 1}},
    };
  }

  @Test(dataProvider = "socketLayouts")
  public void sidTypeBySidNo(String layout, String config, int[] types)
  {
    final USBSID usbsid = new USBSID();
    for (int sid = 0; sid < 4; sid++) {
      assertEquals(usbsid.USBSID_sidtypebysidno(sid, socketConfig(config)), types[sid], layout + ", SID " + sid);
    }
  }
}
