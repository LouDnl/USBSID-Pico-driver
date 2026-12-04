/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * DeviceSelectTest.java (Java driver)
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
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import usbsid.USBSIDDevice.DeviceInfo;

/**
 * Board sort and match tests without USB access.
 */
public class DeviceSelectTest
{
  @AfterMethod
  public void clearTargets()
  {
    USBSIDDevice.settargetserial_USBSID(null);
    USBSIDDevice.settargetindex_USBSID(-1);
  }

  private static List<Integer> path(Integer...ports)
  {
    return Arrays.asList(ports);
  }

  private static DeviceInfo board(String serial, int bus, Integer...ports)
  {
    return new DeviceInfo(serial, "USBSID-Pico v1.5", bus, path(ports), 0);
  }

  private static final Comparator<DeviceInfo> ORDER =
    (a, b) -> USBSIDDevice.compareLocation(a.bus, a.portPath, b.bus, b.portPath);

  /* List devices out of location order */
  private static List<DeviceInfo> listed()
  {
    return Arrays.asList(
      board("BBBB000000000002", 3, 1),
      board("", 1, 4, 2),
      board("AAAA000000000001", 1, 4));
  }

  private static DeviceInfo select(List<DeviceInfo> found, String serial, int index)
  {
    return USBSIDDevice.selectDevice(found, ORDER, d -> d.serial, serial, index);
  }

  @Test
  public void locationOrder()
  {
    assertTrue(USBSIDDevice.compareLocation(1, path(9), 2, path(1)) < 0);
    assertTrue(USBSIDDevice.compareLocation(1, path(1, 9), 1, path(2)) < 0);
    assertTrue(USBSIDDevice.compareLocation(1, path(4), 1, path(4, 1)) < 0);
    assertTrue(USBSIDDevice.compareLocation(1, path(200), 1, path(3)) > 0);
    assertTrue(USBSIDDevice.compareLocation(1, path(), 1, path(1)) < 0);
    assertEquals(USBSIDDevice.compareLocation(1, path(2, 3), 1, path(2, 3)), 0);
  }

  @Test
  public void sortNumbersTheEntries()
  {
    final List<DeviceInfo> sorted = USBSIDDevice.sortDevices(listed());
    assertEquals(sorted.size(), 3);
    assertEquals(sorted.get(0).serial, "AAAA000000000001");
    assertEquals(sorted.get(1).serial, "");
    assertEquals(sorted.get(2).serial, "BBBB000000000002");
    for (int i = 0; i < sorted.size(); i++) assertEquals(sorted.get(i).index, i);
    assertEquals(sorted.get(1).product, "USBSID-Pico v1.5");
    assertEquals(sorted.get(1).portPathString(), "4.2");
    assertThrows(UnsupportedOperationException.class, () -> sorted.remove(0));
    assertTrue(USBSIDDevice.sortDevices(new ArrayList<DeviceInfo>()).isEmpty());
  }

  @Test
  public void deviceInfoFields()
  {
    final List<Integer> ports = new ArrayList<Integer>(path(1, 2));
    final DeviceInfo info = new DeviceInfo(null, null, 0, ports, 0);
    ports.add(3);
    assertEquals(info.serial, "");
    assertEquals(info.product, "");
    assertEquals(info.portPath, path(1, 2));
    assertThrows(UnsupportedOperationException.class, () -> info.portPath.add(3));
    assertEquals(new DeviceInfo("", "", 0, null, 0).portPathString(), "");
  }

  @Test
  public void serialMatch()
  {
    assertTrue(USBSIDDevice.serialMatches("e6614c311b7a2f29", "E6614C311B7A2F29"));
    assertFalse(USBSIDDevice.serialMatches("E6614C311B7A2F29", "E6614C311B7A2F2"));
    assertFalse(USBSIDDevice.serialMatches("", ""));
    assertFalse(USBSIDDevice.serialMatches(null, ""));
    assertFalse(USBSIDDevice.serialMatches("E6614C311B7A2F29", null));
  }

  @Test
  public void noTargetPicksFirstListed()
  {
    final List<DeviceInfo> found = listed();
    assertTrue(select(found, "", -1) == found.get(0));
    assertTrue(select(found, null, -1) == found.get(0));
    assertNull(select(new ArrayList<DeviceInfo>(), "", -1));
  }

  @Test
  public void serialTarget()
  {
    final List<DeviceInfo> found = listed();
    assertTrue(select(found, "aaaa000000000001", -1) == found.get(2));
    /* Serial wins over index */
    assertTrue(select(found, "AAAA000000000001", 2) == found.get(2));
  }

  @Test
  public void absentSerialPicksNothing()
  {
    assertNull(select(listed(), "CCCC000000000003", -1));
    assertNull(select(listed(), "CCCC000000000003", 0));
    assertNull(select(new ArrayList<DeviceInfo>(), "AAAA000000000001", -1));
  }

  @Test
  public void serialReadStopsAtMatch()
  {
    final List<String> read = new ArrayList<String>();
    final Function<String, String> serialOf = s -> { read.add(s); return s; };
    final List<String> found = Arrays.asList("11", "22", "33");
    assertEquals(USBSIDDevice.selectDevice(found, null, serialOf, "22", -1), "22");
    assertEquals(read, Arrays.asList("11", "22"));
    read.clear();
    assertEquals(USBSIDDevice.selectDevice(found, null, serialOf, "", -1), "11");
    assertEquals(USBSIDDevice.selectDevice(found, Comparator.<String>reverseOrder(), serialOf, "", 0), "33");
    assertTrue(read.isEmpty());
  }

  @Test
  public void indexTarget()
  {
    final List<DeviceInfo> found = listed();
    assertTrue(select(found, "", 0) == found.get(2));
    assertTrue(select(found, "", 1) == found.get(1));
    assertTrue(select(found, "", 2) == found.get(0));
    assertNull(select(found, "", 3));
    assertNull(select(new ArrayList<DeviceInfo>(), "", 0));
    assertEquals(found.get(0).serial, "BBBB000000000002");  /* Input order kept */
  }

  @Test
  public void usbxTargets()
  {
    assertTrue(USBSIDDevice.usbxTargetSupported("", -1));
    assertTrue(USBSIDDevice.usbxTargetSupported("AAAA", -1));
    assertTrue(USBSIDDevice.usbxTargetSupported("AAAA", 1));
    assertFalse(USBSIDDevice.usbxTargetSupported("", 0));
    assertFalse(USBSIDDevice.usbxTargetSupported(null, 1));
  }

  @Test
  public void backendSelection()
  {
    assertTrue(USBSIDDevice.usbxSelected(false, false, false));
    assertFalse(USBSIDDevice.usbxSelected(false, true, true));
    assertTrue(USBSIDDevice.usbxSelected(true, true, true));
    assertFalse(USBSIDDevice.usbxSelected(true, false, false));
  }

  @Test
  public void targetSetters()
  {
    USBSIDDevice.settargetserial_USBSID("abcd");
    assertEquals(USBSIDDevice.us_targetSerial, "abcd");
    USBSIDDevice.settargetserial_USBSID(null);
    assertEquals(USBSIDDevice.us_targetSerial, "");
    USBSIDDevice.settargetindex_USBSID(2);
    assertEquals(USBSIDDevice.us_targetIndex, 2);
    USBSIDDevice.settargetindex_USBSID(-7);
    assertEquals(USBSIDDevice.us_targetIndex, -1);
  }

  @Test
  public void noSerialWithoutOpenBoard()
  {
    assertEquals(USBSID.getserial_USBSID(), "");
  }

  @Test
  public void portPathOfChain()
  {
    /* Board, hub, bus root hub */
    assertEquals(USBSIDDevice.portPathFromChain(path(2, 4, 0)), path(4, 2));
    assertEquals(USBSIDDevice.portPathFromChain(path(3)), path(3));
    assertEquals(USBSIDDevice.portPathFromChain(Collections.<Integer>emptyList()), path());
  }

  @Test
  public void descriptorStrings()
  {
    assertEquals(USBSIDDevice.cleanString(null), "");
    assertEquals(USBSIDDevice.cleanString("ABC\0\0"), "ABC");
    assertEquals(USBSIDDevice.cleanString("USBSID-Pico v1.5"), "USBSID-Pico v1.5");
  }

  public static final class FakeId
  {
    public int getBusNumber() { return 3; }
    public int getPortNumber() { return 7; }
  }

  public static final class FakeDevice
  {
    public FakeId getId() { return new FakeId(); }
  }

  @Test
  public void usbxDeviceId() throws ReflectiveOperationException
  {
    assertEquals(USBSIDDevice.usbxIdValue(new FakeDevice(), "getBusNumber"), 3);
    assertEquals(USBSIDDevice.usbxIdValue(new FakeDevice(), "getPortNumber"), 7);
    assertThrows(NoSuchMethodException.class,
      () -> USBSIDDevice.usbxIdValue(new Object(), "getBusNumber"));
  }

  /* Check reflection targets exist in used usb4java-javax version */
  @Test
  public void usb4javaDeviceIdMethods() throws ReflectiveOperationException
  {
    for (String name : new String[] {"org.usb4java.javax.NonHub", "org.usb4java.javax.Hub"}) {
      final Class<?> id = Class.forName(name).getMethod("getId").getReturnType();
      assertEquals(id.getMethod("getBusNumber").getReturnType(), int.class);
      assertEquals(id.getMethod("getPortNumber").getReturnType(), int.class);
      assertEquals(Class.forName(name).getMethod("close").getReturnType(), void.class);
    }
  }

  @Test
  public void sysfsNameJoinsBusAndPorts()
  {
    assertEquals(USBSIDDevice.sysfsName(1, Arrays.asList(3, 2)), "1-3.2");
    assertEquals(USBSIDDevice.sysfsName(2, Arrays.asList(7)), "2-7");
    assertEquals(USBSIDDevice.sysfsName(0, Arrays.asList(7)), "");
    assertEquals(USBSIDDevice.sysfsName(1, Collections.<Integer>emptyList()), "");
  }

  @Test
  public void sysfsStringNeedsMatchingDevice() throws IOException
  {
    final Path root = Files.createTempDirectory("sysfs");
    final Path dir = Files.createDirectory(root.resolve("1-3.2"));
    Files.write(dir.resolve("devnum"), "6\n".getBytes(StandardCharsets.UTF_8));
    Files.write(dir.resolve("serial"), "0123456789ABCDEF\n".getBytes(StandardCharsets.UTF_8));
    final List<Integer> path = Arrays.asList(3, 2);

    assertEquals(USBSIDDevice.readSysfsString(root, 1, path, 6, "serial"), "0123456789ABCDEF");
    assertNull(USBSIDDevice.readSysfsString(root, 1, path, 7, "serial"));
    assertNull(USBSIDDevice.readSysfsString(root, 1, path, 6, "product"));
    assertNull(USBSIDDevice.readSysfsString(root, 1, Arrays.asList(4), 6, "serial"));
  }
}
