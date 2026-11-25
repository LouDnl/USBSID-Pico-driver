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

import org.testng.annotations.AfterMethod;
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
    USBSIDDevice.us_testSink = null;
    USBSIDDevice.resetLinkState();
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
}
