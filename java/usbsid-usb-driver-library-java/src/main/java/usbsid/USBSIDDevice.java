/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * USBSIDDevice.java (Java driver)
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

// import java.io.*;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.MessageFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

import org.usb4java.BufferUtils;
// import org.usb4java;
import org.usb4java.Context;
import org.usb4java.DeviceList;
import org.usb4java.LibUsb;
import org.usb4java.Device;
import org.usb4java.DeviceDescriptor;
import org.usb4java.DeviceHandle;
// import org.usb4java.Interface;
// import org.usb4java.EndpointDescriptor;
import org.usb4java.LibUsbException;
import org.usb4java.Transfer;
import org.usb4java.TransferCallback;

import javax.usb.UsbPipe;
import javax.usb.UsbDevice;
import javax.usb.UsbDeviceDescriptor;
import javax.usb.UsbConfiguration;
import javax.usb.UsbInterface;
import javax.usb.UsbInterfacePolicy;
import javax.usb.UsbEndpoint;
import javax.usb.UsbException;
import javax.usb.UsbHostManager;
import javax.usb.UsbHub;
import javax.usb.UsbIrp;
import javax.usb.UsbAbortException;
import javax.usb.UsbDisconnectedException;
import javax.usb.UsbPlatformException;
import javax.usb.UsbPort;
import javax.usb.UsbServices;
import javax.usb.event.UsbPipeDataEvent;
import javax.usb.event.UsbPipeErrorEvent;
import javax.usb.event.UsbPipeListener;
// import javax.usb.util.*;

// import org.apache.commons.lang3.ObjectUtils.Null;


public class USBSIDDevice {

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

  /* Device constants */
  private static byte US_CFG = 1;
  private static byte US_ITF = 1;
  private static byte US_VDR_ITF = 4;
  private static byte US_EPOUT = (byte)0x02;
  private static byte US_EPIN = (byte)0x82;
  private static byte US_VDR_EPOUT = (byte)0x04;
  private static byte US_VDR_EPIN = (byte)0x84;
  private static short VENDOR_ID = (short)0xCAFE;
  private static short PRODUCT_ID = (short)0x4011;

  /* Mutable */
  public static Object device = null;

  /* Device variables */
  public static boolean us_overrideDriver = false;
  private static boolean us_isUSBX = false;
  private static boolean us_isLIBUSB = false;
  private static boolean us_isLIBUSBvdr = false;
  private static boolean us_useUsbDk = true;
  private static boolean us_isAvailable = false;
  private static boolean us_isOpen = false;

  /** Failed OUT transfers in a row that mark the device lost. */
  private static final int MAX_OUT_FAILURES = 3;
  /** Reply wait of a request without an own timeout, javax.usb path, in ms. */
  private static final int USBX_REPLY_TIMEOUT_MS = 10000;
  /** Wait for the request lock beyond a reply timeout, in ms. */
  private static final int LOCK_SLACK_MS = 10000;

  /** Wait for a command packet to leave, javax.usb path, in ms. */
  private static final int CMD_TIMEOUT_MS = 2000;
  /** System property: board play time of OUT packets in flight, in ms. */
  public static final String MAX_INFLIGHT_PROPERTY = "usbsid.maxinflight";
  /** Default of MAX_INFLIGHT_PROPERTY, in ms. */
  static final int DEFAULT_MAX_INFLIGHT_MS = 30;
  /** Packets in flight allowed regardless of their play time. */
  static final int MIN_INFLIGHT_PACKETS = 2;
  /** Packets in flight never exceeded, for packets of near zero play time. */
  static final int MAX_INFLIGHT_PACKETS = 256;
  /** SID clock cycles per ms, PAL and NTSC within 3 %. */
  private static final int CYCLES_PER_MS = 1000;
  /** Poll interval of an OUT slot wait, in ns. */
  private static final long SLOT_POLL_NS = 20000L;

  /* One request and reply pair at a time */
  private static final ReentrantLock us_requestLock = new ReentrantLock();
  /* One OUT submit or abort at a time, guards us_inflight */
  private static final ReentrantLock us_submitLock = new ReentrantLock();

  /* Asynchronous OUT packets not completed yet, oldest first */
  private static final class InFlight
  {
    final BooleanSupplier done;
    final long cycles;

    InFlight(BooleanSupplier done, long cycles)
    {
      this.done = done;
      this.cycles = cycles;
    }
  }
  private static final ArrayDeque<InFlight> us_inflight = new ArrayDeque<InFlight>();
  private static long us_inflightCycles = 0;
  private static volatile long us_maxInflightCycles =
    (long)Math.max(0, Integer.getInteger(MAX_INFLIGHT_PROPERTY, DEFAULT_MAX_INFLIGHT_MS)) * CYCLES_PER_MS;
  private static volatile boolean us_deviceLost = false;
  /* libusb error code of last failed open, 0 without one */
  private static volatile int us_openError = 0;
  private static volatile long us_outErrors = 0;
  private static int us_outFailures = 0;

  /* Replaces the USB OUT path when set, for tests without a board */
  static volatile Predicate<byte[]> us_testSink = null;
  /* Completion of a test sink packet, untracked when null */
  static volatile Function<byte[], BooleanSupplier> us_testCompletion = null;

  /* Board to open: serial wins over index, empty and -1 select first match */
  static volatile String us_targetSerial = "";
  static volatile int us_targetIndex = -1;
  /* Serial of open board */
  private static volatile String us_openedSerial = "";

  /** Maximum hubs between root hub and board, board included */
  private static final int MAX_PORT_DEPTH = 8;

  /* Linux sysfs directory of USB devices */
  private static final Path SYSFS_USB = Paths.get("/sys/bus/usb/devices");

  /** One attached board, see enumerate_USBSID() */
  public static final class DeviceInfo
  {
    /** Serial number, empty when unreadable */
    public final String serial;
    /** Product string, empty when unreadable. */
    public final String product;
    /** USB bus number, 0 when unknown. */
    public final int bus;
    /** Port numbers from root hub to board, unmodifiable, empty when unknown */
    public final List<Integer> portPath;
    /** Position in bus and port path order, see settargetindex_USBSID() */
    public final int index;

    public DeviceInfo(String serial, String product, int bus, List<Integer> portPath, int index)
    {
      this.serial = (serial == null) ? "" : serial;
      this.product = (product == null) ? "" : product;
      this.bus = bus;
      this.portPath = (portPath == null) ? Collections.<Integer>emptyList()
        : Collections.unmodifiableList(new ArrayList<Integer>(portPath));
      this.index = index;
    }

    /** @return port path joined with dots, for example "1.4" */
    public String portPathString()
    {
      final StringBuilder path = new StringBuilder();
      for (Integer port : portPath) {
        if (path.length() > 0) path.append('.');
        path.append(port.intValue());
      }
      return path.toString();
    }

    @Override
    public String toString()
    {
      return "board " + index + ": serial " + serial + " @ bus=" + bus
        + " port=" + portPathString() + " product " + product;
    }
  }

  private class USBX {

    /* javax.usb */
    private static UsbPipe pipe_out = null;
    private static UsbPipe pipe_in = null;
    private static UsbDevice xdevice = null;
    private static UsbConfiguration config = null;
    private static UsbInterface iface = null;
    private static UsbEndpoint ep_out = null;
    private static UsbEndpoint ep_in = null;
    private static volatile UsbIrp lastOutIrp = null;

    /* Asynchronous OUT errors arrive as pipe events */
    private static final UsbPipeListener outListener = new UsbPipeListener() {
      @Override
      public void errorEventOccurred(UsbPipeErrorEvent event)
      {
        final UsbException error = event.getUsbException();
        if (error instanceof UsbAbortException) return;
        logger.warning("[USBSID] OUT transfer failed: " + error);
        noteOutError((error instanceof UsbPlatformException)
          && ((UsbPlatformException)error).getErrorCode() == LibUsb.ERROR_NO_DEVICE);
      }

      @Override
      public void dataEventOccurred(UsbPipeDataEvent event)
      {
        noteOutOk();
      }
    };

    private static synchronized void openUSBX()
      throws UsbException
    {
      logger.info("[USBSID] Using USBX");
      final String serial = us_targetSerial;
      if (!usbxTargetSupported(serial, us_targetIndex)) {
          logger.warning("[USBSID] A target index needs a libusb driver, set a target serial number");
          return;
      }
      xdevice = findUSBSIDX(rootHubX(), serial);
      if (xdevice == null)
      {
          logNotFound(serial, -1);
          return;
      }
      device = xdevice;
      config = xdevice.getUsbConfiguration(US_CFG);
      iface = config.getUsbInterface(US_ITF);
      if (iface.isClaimed()) {
        try {
          logger.fine("[USBSID] Found unreleased interface, releasing.");
          iface.release();
        } catch (UsbException e) {
          logger.fine("[USBSID] Releasing interface failed, forcing release.");
          forceReleaseClaim(iface);
        }
      }
      iface.claim(new UsbInterfacePolicy()
      {
        @Override
        public boolean forceClaim(UsbInterface usbInterface)
        {
          return true;
        }
      });

      ep_out = iface.getUsbEndpoint(US_EPOUT);
      pipe_out = ep_out.getUsbPipe();
      lastOutIrp = null;
      clearInflight();
      pipe_out.addUsbPipeListener(outListener);
      pipe_out.open();
      ep_in = iface.getUsbEndpoint(US_EPIN);
      pipe_in = ep_in.getUsbPipe();
      pipe_in.open();
      drainInX();  /* Drop replies left by an earlier process */
      us_openedSerial = readStringX(xdevice, true);
      us_isOpen = true;
    }

    private static synchronized void closeUSBX()
      throws UsbException
    {
      us_isOpen = false;
      try { if (pipe_in != null) pipe_in.close(); } catch (UsbException e) { /* disconnected */ }
      try { if (pipe_out != null) pipe_out.close(); } catch (UsbException e) { /* disconnected */ }
      if (pipe_out != null) pipe_out.removeUsbPipeListener(outListener);
      if (iface != null && iface.isClaimed()) {
        try { iface.release(); } catch (UsbException e) {
          logger.fine("[USBSID] Releasing interface failed, forcing release.");
          forceReleaseClaim(iface);
        }
      }
    }

    private static void forceReleaseClaim(UsbInterface iface) {
      try {
        int ifaceNum = iface.getUsbInterfaceDescriptor().bInterfaceNumber() & 0xFF;
        /* Path: Interface.configuration -> Configuration.device -> AbstractDevice.claimedInterfaces */
        Object abstractDevice = getReflectField(getReflectField(iface, "configuration"), "device");
        if (abstractDevice == null) { logger.warning("[USBSID] forceReleaseClaim: AbstractDevice not found"); return; }
        /* Find claimed-interfaces Set field (name varies by usb4java version: claimedInterfaceNumbers / claimedInterfaces) */
        java.lang.reflect.Field claimedField = null;
        Class<?> cls = abstractDevice.getClass();
        byte ifaceNumByte = (byte) ifaceNum;
        while (cls != null && claimedField == null) {
          for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
            if (java.util.Set.class.isAssignableFrom(f.getType())) {
              f.setAccessible(true);
              Object val = f.get(abstractDevice);
              if (val instanceof java.util.Set) {
                java.util.Set<?> s = (java.util.Set<?>) val;
                if (s.contains(ifaceNum) || s.contains(ifaceNumByte) || s.contains((Integer) ifaceNum)) {
                  claimedField = f;
                  break;
                }
              }
            }
          }
          cls = cls.getSuperclass();
        }
        if (claimedField == null) {
          logger.warning("[USBSID] forceReleaseClaim: claimed-interfaces Set field not found in " + abstractDevice.getClass().getName());
          return;
        }
        claimedField.setAccessible(true);
        @SuppressWarnings("rawtypes")
        java.util.Set claimed = (java.util.Set) claimedField.get(abstractDevice);
        claimed.remove(ifaceNum);
        claimed.remove(ifaceNumByte);
        logger.info("[USBSID] Force-cleared stale usb4java claim state for interface " + ifaceNum);
      } catch (Exception e) {
        logger.warning("[USBSID] forceReleaseClaim failed: " + e.getMessage());
      }
    }

    private static Object getReflectField(Object obj, String name) {
      if (obj == null) return null;
      try {
        Class<?> cls = obj.getClass();
        while (cls != null) {
          try {
            java.lang.reflect.Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(obj);
          } catch (NoSuchFieldException e) { cls = cls.getSuperclass(); }
        }
      } catch (Exception e) { /* ignore */ }
      return null;
    }

    /* Rescan device tree for plug changes, return its root */
    private static UsbHub rootHubX()
      throws UsbException
    {
      final UsbServices services = UsbHostManager.getUsbServices();
      if (services instanceof org.usb4java.javax.Services) {
        try {
          ((org.usb4java.javax.Services) services).scan();
        } catch (RuntimeException e) {
          logger.fine("[USBSID] USB device scan failed: " + e);
        }
      }
      return services.getRootUsbHub();
    }

    /* Collect all boards below hub in tree order */
    private static void collectUSBSIDX(UsbHub hub, List<UsbDevice> found)
    {
      for (Object attached : hub.getAttachedUsbDevices())
        {
          final UsbDevice dev = (UsbDevice) attached;
          if (dev.isUsbHub())
          {
            collectUSBSIDX((UsbHub) dev, found);
          }
          else
          {
            final UsbDeviceDescriptor desc = dev.getUsbDeviceDescriptor();
            if (desc.idVendor() == VENDOR_ID &&
                desc.idProduct() == PRODUCT_ID) found.add(dev);
          }
        }
    }

    /* Find first board in tree order, or board matching serial */
    private static UsbDevice findUSBSIDX(UsbHub hub, String serial)
    {
      final List<UsbDevice> found = new ArrayList<UsbDevice>();
      collectUSBSIDX(hub, found);
      final UsbDevice target =
        selectDevice(found, null, dev -> readStringX(dev, true), serial, -1);
      for (UsbDevice dev : found) {
        if (dev != target) releaseHandleX(dev);
      }
      return target;
    }

    /* Read serial or product string from sysfs, null when unavailable. Fits
       usb4java-javax devices only. */
    private static String sysfsStringX(UsbDevice dev, boolean serial)
    {
      if (!dev.getClass().getName().startsWith("org.usb4java.javax.")) return null;
      try {
        return readSysfsString(SYSFS_USB, usbxIdValue(dev, "getBusNumber"),
          portPathX(dev), usbxIdValue(dev, "getDeviceAddress"),
          serial ? "serial" : "product");
      } catch (ReflectiveOperationException | RuntimeException e) {
        logger.fine("[USBSID] Reading a sysfs string failed: " + e);
      }
      return null;
    }

    /* Read serial or product string, empty when unreadable. Linux sysfs leaves
       a board closed, a descriptor read opens it: usb4java-javax keeps that
       handle, see releaseHandleX() */
    private static String readStringX(UsbDevice dev, boolean serial)
    {
      final String cached = sysfsStringX(dev, serial);
      if (cached != null) return cached;
      try {
        return cleanString(serial ? dev.getSerialNumberString() : dev.getProductString());
      } catch (UsbException | UnsupportedEncodingException | RuntimeException e) {
        logger.fine("[USBSID] Reading a string descriptor failed: " + e);
      }
      return "";
    }

    /* Close handle kept by usb4java-javax. Open board shares its handle with
       claim and keeps it. */
    private static void releaseHandleX(UsbDevice dev)
    {
      if (us_isOpen && dev == xdevice) return;
      try {
        usbxClose(dev);
      } catch (ReflectiveOperationException | RuntimeException e) {
        logger.fine("[USBSID] Closing a device handle failed: " + e);
      }
    }

    /* Return port numbers from root hub to dev. javax.usb reports list slots,
       physical numbers come from usb4java device id. */
    private static List<Integer> portPathX(UsbDevice dev)
      throws ReflectiveOperationException
    {
      final List<Integer> chain = new ArrayList<Integer>();
      UsbDevice node = dev;
      /* One step beyond depth limit reaches bus root hub */
      for (int depth = 0; node != null && depth <= MAX_PORT_DEPTH; depth++) {
        if (node.isUsbHub() && ((UsbHub) node).isRootUsbHub()) break;
        chain.add(usbxIdValue(node, "getPortNumber"));
        final UsbPort port = node.getParentUsbPort();
        node = (port == null) ? null : port.getUsbHub();
      }
      return portPathFromChain(chain);
    }

    private static synchronized List<DeviceInfo> enumerateX()
    {
      final List<DeviceInfo> list = new ArrayList<DeviceInfo>();
      try {
        final List<UsbDevice> found = new ArrayList<UsbDevice>();
        collectUSBSIDX(rootHubX(), found);
        for (UsbDevice dev : found) {
          int bus = 0;
          List<Integer> path = Collections.<Integer>emptyList();
          try {
            final int number = usbxIdValue(dev, "getBusNumber");
            path = portPathX(dev);
            bus = number;
          } catch (ReflectiveOperationException | RuntimeException e) {
            logger.fine("[USBSID] Reading the USB location failed: " + e);
          }
          list.add(new DeviceInfo(readStringX(dev, true), readStringX(dev, false), bus, path, 0));
          releaseHandleX(dev);
        }
      } catch (UsbException | RuntimeException e) {
        logger.warning("[USBSID] Listing USB devices failed: " + e);
      }
      return list;
    }

    private static boolean asyncWriteX(byte[] buffer)
      throws UsbException
    {
      us_submitLock.lock();
      try {
        final UsbIrp irp = pipe_out.asyncSubmit(buffer);
        lastOutIrp = irp;
        trackInflight(irp::isComplete, packetCycles(buffer));
        return true;
      } catch (UsbDisconnectedException UDE) {
        logger.info("[USBSID] was already disconnected");
        noteDeviceGone();
      } finally {
        us_submitLock.unlock();
      }
      return false;
    }

    /* Submit under submit lock, null when lock stays busy */
    private static UsbIrp submitX(byte[] buffer, int timeout_ms)
      throws UsbException
    {
      try {
        if (!us_submitLock.tryLock(timeout_ms, TimeUnit.MILLISECONDS)) {
          logger.warning("[USBSID] OUT pipe busy for " + timeout_ms + " ms, packet skipped");
          noteOutError(false);
          return null;
        }
      } catch (InterruptedException IE) {
        Thread.currentThread().interrupt();
        return null;
      }
      try {
        return pipe_out.asyncSubmit(buffer);
      } finally {
        us_submitLock.unlock();
      }
    }

    /* Submit and wait for completion, false on lock or completion timeout */
    private static boolean submitAndAwaitX(byte[] buffer, int timeout_ms)
      throws UsbException
    {
      final UsbIrp irp = submitX(buffer, timeout_ms);
      if (irp == null) return false;
      awaitIrp(irp, timeout_ms);
      if (!irp.isComplete()) {
        logger.warning("[USBSID] OUT packet not sent within " + timeout_ms + " ms");
        noteOutError(false);
        return false;
      }
      if (irp.isUsbException()) throw irp.getUsbException();
      return true;
    }

    private static void syncWriteX(byte[] buffer)
      throws UsbException
    {
      try {
        submitAndAwaitX(buffer, CMD_TIMEOUT_MS);
      } catch (UsbDisconnectedException UDE) {
        logger.info("[USBSID] was already disconnected");
        noteDeviceGone();
      }
    }

    /* Drop queued OUT packets, wait for one on wire, false on timeout */
    private static boolean discardX(int timeout_ms)
    {
      try {
        if (!us_submitLock.tryLock(timeout_ms, TimeUnit.MILLISECONDS)) return false;
      } catch (InterruptedException IE) {
        Thread.currentThread().interrupt();
        return false;
      }
      try {
        if (pipe_out != null && us_isOpen) pipe_out.abortAllSubmissions();
        return true;
      } catch (RuntimeException E) {
        logger.warning("[USBSID] Aborting OUT packets failed: " + E);
        return false;
      } finally {
        /* Aborted IRPs never complete */
        lastOutIrp = null;
        clearInflight();
        us_submitLock.unlock();
      }
    }

    /* Wait until the IRP completes or a timeout passes */
    private static void awaitIrp(UsbIrp irp, int timeout_ms)
    {
      final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout_ms);
      long left;
      while (!irp.isComplete() && (left = deadline - System.nanoTime()) > 0) {
        irp.waitUntilComplete(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(left)));
      }
    }

    /* IRPs complete in order, the last one covers all queued writes */
    private static boolean awaitOutX(int timeout_ms)
    {
      final UsbIrp irp = lastOutIrp;
      if (irp == null) return true;
      awaitIrp(irp, timeout_ms);
      return irp.isComplete() && !irp.isUsbException();
    }

    /* Discard stale IN data, short timeout. Reads through libusb: an empty pipe
       read only aborts after the usb4java-javax timeout (default 5 s). Call
       without a pending IN submission. */
    private static void drainInX()
    {
      try {
        final DeviceHandle handle = usbxHandle(xdevice);
        final byte ep = ep_in.getUsbEndpointDescriptor().bEndpointAddress();
        final ByteBuffer junk = ByteBuffer.allocateDirect(128);
        for (int i = 0; i < 8; i++) {
          final int r = LibUsb.bulkTransfer(handle, ep, junk, IntBuffer.allocate(1), 15);
          if (r == LibUsb.ERROR_PIPE || r == LibUsb.ERROR_OVERFLOW) {
            LibUsb.clearHalt(handle, ep);
            continue;
          }
          if (r != LibUsb.SUCCESS) break;  /* Timeout: nothing left */
        }
      } catch (ReflectiveOperationException | RuntimeException e) {
        logger.warning("[USBSID] Dropping stale replies failed: " + e);
      }
    }

    /* Returns the received bytes, at most len, null on timeout or disconnect */
    private static byte[] syncReadX(byte[] buffer, int len, int timeout_ms)
      throws UsbException
    {
      /* Beats me why this is, but hey it works ;) */
      byte[] data = new byte[len * 2]; /* double the read length for 2nd URB package */
      try {
        if (!submitAndAwaitX(buffer, Math.min(timeout_ms, CMD_TIMEOUT_MS))) return null;
        final UsbIrp irp = pipe_in.asyncSubmit(data);
        awaitIrp(irp, timeout_ms);
        /* A bulk IN transfer retries until aborted */
        if (!irp.isComplete()) pipe_in.abortAllSubmissions();
        if (!irp.isComplete() || (irp.getUsbException() instanceof UsbAbortException)) {
          logger.warning("[USBSID] No reply within " + timeout_ms + " ms");
          drainInX();  /* Drop a late reply */
          return null;
        }
        if (irp.isUsbException()) {
          drainInX();
          throw irp.getUsbException();
        }
        return Arrays.copyOf(data, Math.min(irp.getActualLength(), len));
      } catch (UsbDisconnectedException UDE) {
        logger.info("[USBSID] was already disconnected");
        noteDeviceGone();
      }
      return null;
    }

  }

  private class USBL {

    /* usb4java.libusb */
    private static Context ctx = null;
    private static DeviceList devicelist = null;
    private static Device ldevice = null;
    private static DeviceHandle devh = null;
    private static Transfer transfer_out = null;
    private static ByteBuffer out_buffer = null;
    private static byte ep_out = 0;
    private static byte ep_in = 0;
    private static byte[] claim_itfs = {0, 1};

    private static int len_out_buffer = 64;
    private static int timeout = 2000;
    private static int LIBUSB_OPTION_LOG_LEVEL = 0;
    private static int LIBUSB_OPTION_USE_USBDK = 1;
    private static short ACM_CTRL_DTR = 0x01;
    private static short ACM_CTRL_RTS = 0x02;

    private static final Object out_lock = new Object();
    private static volatile boolean out_pending = false;
    private static volatile boolean out_ok = true;

    private static boolean kernel_isDetached = false;
    private static int result = -1;

    private static void openLIBUSB()
      throws LibUsbException
    {
      if (us_useUsbDk) {
        ep_out = US_EPOUT;
        ep_in = US_EPIN;
        claim_itfs = new byte[]{0, US_ITF};
        logger.info("[USBSID] Using LIBUSB with USBDK");
      } else if (us_isLIBUSBvdr) {
        ep_out = US_VDR_EPOUT;
        ep_in = US_VDR_EPIN;
        claim_itfs = new byte[]{US_VDR_ITF};
        logger.info("[USBSID] Using LIBUSB with Vendor endpoint");
      } else {
        ep_out = US_EPOUT;
        ep_in = US_EPIN;
        claim_itfs = new byte[]{0, US_ITF};
        logger.info("[USBSID] Using LIBUSB");
      }

      ctx = new Context();
      result = LibUsb.init(ctx);
      if (result != LibUsb.SUCCESS) {
        ctx = null;
        throw new LibUsbException("[USBSID] Unable to initialize libusb.", result);
      }

      LibUsb.setOption(ctx, LIBUSB_OPTION_LOG_LEVEL, 0); /* 4 for max verbose logging */
      if (us_useUsbDk) LibUsb.setOption(ctx, LIBUSB_OPTION_USE_USBDK, 1);

      boolean opened = false;
      try {
        final String serial = us_targetSerial;
        final int index = us_targetIndex;
        findLUSBSID(VENDOR_ID, PRODUCT_ID, serial, index);
        if (ldevice == null) {
          logNotFound(serial, index);
          return;
        }
        if (devh == null) {  /* A serial target is open already */
          final DeviceHandle handle = new DeviceHandle();
          result = LibUsb.open(ldevice, handle);
          if (result != LibUsb.SUCCESS) {
            String error = "[USBSID] Opening device unsuccessful";
            logger.severe(error);
            throw(new LibUsbException(error, result));
          }
          devh = handle;
        }
        final DeviceDescriptor descriptor = new DeviceDescriptor();
        final String openedSerial =
          (LibUsb.getDeviceDescriptor(ldevice, descriptor) == LibUsb.SUCCESS)
          ? readStringL(devh, descriptor.iSerialNumber()) : "";

        detachKernelDriver();
        configureDevice();
        drainInL();  /* Drop replies left by an earlier process */
        initOutBuffer();
        us_openedSerial = openedSerial;
        us_isOpen = true;
        device = ldevice;
        opened = true;
      } finally {
        if (!opened) releaseLIBUSB(true);
      }
    }

    private static void closeLIBUSB()
      throws LibUsbException
    {
      us_isOpen = false;
      if (devh == null) {
        releaseLIBUSB(false);
        return;
      }
      try {
        deinitOutBuffer();
        int result = LibUsb.releaseInterface(devh, claim_itfs[claim_itfs.length - 1]);
        if (result != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Unable to release interface", result);
        if (kernel_isDetached) {
          releaseInterface();
        }
      } finally {
        releaseLIBUSB(!out_pending);  /* A pending transfer keeps the handle open */
      }
    }

    /* Free handle, device reference and context */
    private static void releaseLIBUSB(boolean closeHandle)
    {
      if (closeHandle && devh != null) closeHandleL();
      devh = null;
      if (ldevice != null) {
        if (device == ldevice) device = null;
        LibUsb.unrefDevice(ldevice);
        ldevice = null;
      }
      us_isAvailable = false;
      if (ctx != null) {
        LibUsb.exit(ctx);
        ctx = null;
      }
    }

    /* Close handle between request and reply pairs */
    private static void closeHandleL()
    {
      try {
        if (!us_requestLock.tryLock()
            && !us_requestLock.tryLock((long)LOCK_SLACK_MS, TimeUnit.MILLISECONDS)) {
          logger.warning("[USBSID] A request is pending, the device handle stays open");
          return;
        }
      } catch (InterruptedException IE) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        LibUsb.close(devh);
        devh = null;
      } finally {
        us_requestLock.unlock();
      }
    }

    /* Board found in libusb device list */
    private static final class Candidate
    {
      final Device dev;
      final byte iSerial;
      final int bus;
      final List<Integer> path;

      Candidate(Device dev, DeviceDescriptor descriptor)
      {
        this.dev = dev;
        this.iSerial = descriptor.iSerialNumber();
        this.bus = LibUsb.getBusNumber(dev);
        this.path = portPathL(dev);
      }
    }

    /* Set ldevice to referenced target board, null when absent. Serial match
       leaves devh open. */
    private static void findLUSBSID(short vendorId, short productId, String serial, int index)
      throws LibUsbException
    {
      ldevice = null;
      devh = null;
      us_isAvailable = false;

      /* Read the USB device list */
      devicelist = new DeviceList();
      int result = LibUsb.getDeviceList(ctx, devicelist);
      if (result < 0) throw new LibUsbException("[USBSID] Unable to get device list", result);

      try
      {
        // Iterate over all devices and collect the matching ones
        final List<Candidate> found = new ArrayList<Candidate>();
        for (Device dev: devicelist)
        {
          DeviceDescriptor descriptor = new DeviceDescriptor();
          if (LibUsb.getDeviceDescriptor(dev, descriptor) != LibUsb.SUCCESS) continue;
          if (descriptor.idVendor() == vendorId && descriptor.idProduct() == productId) {
            found.add(new Candidate(dev, descriptor));
          }
        }
        final Candidate target = selectDevice(found,
          (a, b) -> compareLocation(a.bus, a.path, b.bus, b.path),
          candidate -> probeSerialL(candidate, serial),
          serial, index);
        if (target != null) {
          ldevice = LibUsb.refDevice(target.dev);  /* Outlives the device list */
          us_isAvailable = true;
        }
      }
      finally
      {
        /* Ensure the allocated device list is freed */
        LibUsb.freeDeviceList(devicelist, true);
      }
    }

    /* Read serial through open handle, kept in devh on match */
    private static String probeSerialL(Candidate candidate, String wanted)
    {
      final DeviceHandle probe = new DeviceHandle();
      if (LibUsb.open(candidate.dev, probe) != LibUsb.SUCCESS) return "";
      boolean keep = false;
      try {
        final String serial = readStringL(probe, candidate.iSerial);
        keep = serialMatches(wanted, serial);
        if (keep) devh = probe;
        return serial;
      } finally {
        if (!keep) LibUsb.close(probe);
      }
    }

    /* Read string descriptor as ASCII, empty when absent or unreadable */
    private static String readStringL(DeviceHandle handle, byte index)
    {
      if (index == 0) return "";
      final StringBuffer text = new StringBuffer(256);
      final int length = LibUsb.getStringDescriptorAscii(handle, index, text);
      return (length > 0) ? cleanString(text.toString()) : "";
    }

    /* Return port numbers from root hub to device, empty on failure */
    private static List<Integer> portPathL(Device dev)
    {
      final ByteBuffer ports = ByteBuffer.allocateDirect(MAX_PORT_DEPTH);
      final int count = LibUsb.getPortNumbers(dev, ports);
      final List<Integer> path = new ArrayList<Integer>();
      for (int i = 0; i < count; i++) path.add(ports.get(i) & 0xFF);
      return path;
    }

    /* List boards in own context, open device state untouched */
    private static List<DeviceInfo> enumerateL()
    {
      final List<DeviceInfo> list = new ArrayList<DeviceInfo>();
      try {
        final Context context = new Context();
        final int init = LibUsb.init(context);
        if (init != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Unable to initialize libusb.", init);
        try {
          LibUsb.setOption(context, LIBUSB_OPTION_LOG_LEVEL, 0);
          if (us_useUsbDk) LibUsb.setOption(context, LIBUSB_OPTION_USE_USBDK, 1);
          final DeviceList devices = new DeviceList();
          final int count = LibUsb.getDeviceList(context, devices);
          if (count < 0) throw new LibUsbException("[USBSID] Unable to get device list", count);
          try {
            for (Device dev : devices) {
              final DeviceDescriptor descriptor = new DeviceDescriptor();
              if (LibUsb.getDeviceDescriptor(dev, descriptor) != LibUsb.SUCCESS) continue;
              if (descriptor.idVendor() != VENDOR_ID || descriptor.idProduct() != PRODUCT_ID) continue;
              String serial = "";
              String product = "";
              final DeviceHandle handle = new DeviceHandle();
              if (LibUsb.open(dev, handle) == LibUsb.SUCCESS) {
                try {
                  serial = readStringL(handle, descriptor.iSerialNumber());
                  product = readStringL(handle, descriptor.iProduct());
                } finally {
                  LibUsb.close(handle);
                }
              }
              list.add(new DeviceInfo(serial, product, LibUsb.getBusNumber(dev), portPathL(dev), 0));
            }
          } finally {
            LibUsb.freeDeviceList(devices, true);
          }
        } finally {
          LibUsb.exit(context);
        }
      } catch (RuntimeException e) {  /* Includes LibUsbException */
        logger.warning("[USBSID] Listing USB devices failed: " + e);
      }
      return list;
    }

    private static void configureDevice()
    {
      try {
        ByteBuffer buffer = ByteBuffer.allocateDirect(0);
        result = LibUsb.controlTransfer(devh, (byte)0x21, (byte)0x22, (short)(ACM_CTRL_DTR | ACM_CTRL_RTS), (short)0, buffer, (long)100);
      } catch (LibUsbException LUE) {
        logger.info("[USBSID] CONFIG ERROR: " + result);
      }
    }

    private static void initOutBuffer()
    {
      try {
        out_buffer = LibUsb.devMemAlloc(devh, len_out_buffer);
        if (out_buffer == null) throw new Exception("[USBSID] LibUsb.devMemAlloc failed", null);
      } catch (Exception e) {
        logger.info("[USBSID] Unable to use devMemAlloc, allocating default");
        out_buffer = BufferUtils.allocateByteBuffer(len_out_buffer);
      }
      out_pending = false;
      transfer_out = LibUsb.allocTransfer();
      LibUsb.fillBulkTransfer(transfer_out, devh, ep_out, out_buffer, usb_out, null, timeout);
    }

    private static void deinitOutBuffer()
    {
      synchronized (out_lock) {
        if (transfer_out == null) return;
        if (out_pending) {
          LibUsb.cancelTransfer(transfer_out);
          waitPendingL(1000);
        }
        if (out_pending) {  /* Still in flight, transfer and buffer stay allocated */
          transfer_out = null;
          out_buffer = null;
          return;
        }
        LibUsb.freeTransfer(transfer_out);
        transfer_out = null;
        try {
          LibUsb.devMemFree(devh, out_buffer, len_out_buffer);
        } catch (Exception e) {
          logger.info("[USBSID] Unable to use devMemFree, freeing default");
          out_buffer = null;
        }
      }
    }

    private static void detachKernelDriver()
    {
      for (byte itf : claim_itfs) {
        if (LibUsb.kernelDriverActive(devh, itf) == 1) {
          try {
            result = LibUsb.detachKernelDriver(devh, itf);
            if (result != LibUsb.SUCCESS || result != LibUsb.ERROR_NOT_SUPPORTED) throw new LibUsbException("[USBSID] Unable to claim interface", result);
          } catch (LibUsbException LUE) {
            logger.info(MessageFormat.format("[USBSID] Detaching kerneldriver for interface {0} result: {1}", itf, LUE.getMessage()));
          }
        }
        try {
          result = LibUsb.claimInterface(devh, itf);
          if (result != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Unable to claim interface", result);
        } catch (LibUsbException LUE) {
          logger.info(MessageFormat.format("[USBSID] Claiming interface {0} result: {1}", itf, LUE.getMessage()));
        }
      }
      kernel_isDetached = true;
    }

    private static void releaseInterface()
    {
      for (byte itf : claim_itfs) {
        if (LibUsb.kernelDriverActive(devh, itf) == 1) {
          try {
            result = LibUsb.detachKernelDriver(devh, itf);
            if (result != LibUsb.SUCCESS || result != LibUsb.ERROR_NOT_SUPPORTED) throw new LibUsbException("[USBSID] Unable to claim interface", result);
          } catch (LibUsbException LUE) {
            logger.info(MessageFormat.format("[USBSID] Detaching kerneldriver for interface {0} result: {1}", itf, LUE.getMessage()));
          }
        }
        try {
          result = LibUsb.releaseInterface(devh, itf);
          if (result != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Unable to release interface", result);
        } catch (LibUsbException LUE) {
          logger.info(MessageFormat.format("[USBSID] Release interface {0} result: {1}", itf, LUE.getMessage()));
        }
      }
      kernel_isDetached = false;
    }

    /* Handle events until the OUT transfer completes or a timeout passes */
    private static boolean waitPendingL(int timeout_ms)
    {
      final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout_ms);
      while (out_pending) {
        if (System.nanoTime() - deadline > 0) return false;
        LibUsb.handleEventsTimeout(ctx, 1000L);  /* us */
      }
      return true;
    }

    private static boolean awaitOutL(int timeout_ms)
    {
      synchronized (out_lock) {
        return waitPendingL(timeout_ms) && out_ok;
      }
    }

    /* Cancel a pending OUT transfer, false when it stays pending */
    private static boolean discardL(int timeout_ms)
    {
      synchronized (out_lock) {
        if (transfer_out == null || !out_pending) return true;
        LibUsb.cancelTransfer(transfer_out);  /* Fails when completed meanwhile */
        return waitPendingL(timeout_ms);
      }
    }

    private static boolean asyncWriteL(byte[] buffer)
    {
      synchronized (out_lock) {
        if (transfer_out == null) return false;
        /* The buffer belongs to libusb while a transfer is pending */
        if (!waitPendingL(timeout)) throw new LibUsbException("[USBSID] Previous transfer pending", LibUsb.ERROR_BUSY);
        out_buffer.clear();
        out_buffer.put(buffer);
        while (out_buffer.hasRemaining()) out_buffer.put((byte)0);
        out_buffer.clear();
        out_ok = true;
        out_pending = true;
        int result = LibUsb.submitTransfer(transfer_out);
        if (result != LibUsb.SUCCESS) {
          out_pending = false;
          out_ok = false;
          throw new LibUsbException("[USBSID] Transfer failed", result);
        }
        LibUsb.handleEventsTimeout(ctx, 1000L);  /* us */
        return out_ok;
      }
    }

    private static void syncWriteL(byte[] buffer)
      throws LibUsbException
    {
      if (devh == null) throw new LibUsbException("[USBSID] Device is not open", LibUsb.ERROR_NO_DEVICE);
      try {
        ByteBuffer b = ByteBuffer.allocateDirect(buffer.length);
        b.put(buffer);
        IntBuffer transfered = IntBuffer.allocate(1);
        result = LibUsb.bulkTransfer(devh, ep_out, b, transfered, timeout);
        if (result == LibUsb.ERROR_NO_DEVICE) noteDeviceGone();
        if (result != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Transfer failed", result);
        result = LibUsb.handleEventsTimeout(null, timeout);
        if (result != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] Unable to handle events", result);
      } catch (LibUsbException LUE) {
        throw new LibUsbException(LUE.getMessage(), LUE.getErrorCode());
      }
    }

    /* Discard stale IN data, short timeout */
    private static void drainInL()
    {
      final ByteBuffer junk = ByteBuffer.allocateDirect(128);
      for (int i = 0; i < 8; i++) {
        final IntBuffer got = IntBuffer.allocate(1);
        final int r = LibUsb.bulkTransfer(devh, ep_in, junk, got, 15);
        if (r == LibUsb.ERROR_PIPE || r == LibUsb.ERROR_OVERFLOW) {
          LibUsb.clearHalt(devh, ep_in);
          continue;
        }
        if (r != LibUsb.SUCCESS) break;  /* Timeout: nothing left */
      }
    }

    /* Returns the received bytes, at most len */
    private static byte[] syncReadL(byte[] buffer, int len, int timeout_ms)
      throws LibUsbException
    {
      if (devh == null) throw new LibUsbException("[USBSID] Device is not open", LibUsb.ERROR_NO_DEVICE);
      try {
        ByteBuffer b_out = ByteBuffer.allocateDirect(buffer.length);
        b_out.put(buffer);
        IntBuffer t_out = IntBuffer.allocate(1);
        int r_out = LibUsb.bulkTransfer(devh, ep_out, b_out, t_out, timeout);
        if (r_out == LibUsb.ERROR_NO_DEVICE) noteDeviceGone();
        if (r_out != LibUsb.SUCCESS) throw new LibUsbException("[USBSID] OUT transfer failed", r_out);
        /* Beats me why this is, but hey it works ;) */
        ByteBuffer data = ByteBuffer.allocateDirect(len * 2); /* double the read length for 2nd URB package */
        IntBuffer t_in = IntBuffer.allocate(1);
        int r_in = LibUsb.bulkTransfer(devh, ep_in, data, t_in, timeout_ms);
        if (r_in != LibUsb.SUCCESS) {
          if (r_in == LibUsb.ERROR_NO_DEVICE) {
            noteDeviceGone();
          } else {
            if (r_in == LibUsb.ERROR_PIPE || r_in == LibUsb.ERROR_OVERFLOW) LibUsb.clearHalt(devh, ep_in);
            drainInL();  /* Drop a late reply */
          }
          throw new LibUsbException("[USBSID] IN transfer failed", r_in);
        }
        byte[] b_in = new byte[Math.max(0, Math.min(t_in.get(0), len))];
        data.get(b_in);
        return b_in;
      } catch (LibUsbException LUE) {
        throw new LibUsbException(LUE.getMessage(), LUE.getErrorCode());
      }
    }

    private static TransferCallback usb_out = new TransferCallback()
    {
      @Override
      public void processTransfer(Transfer transfer)
      {
        /* Keep the transfer on error or cancel, a later write reuses it */
        if(transfer.status() != LibUsb.TRANSFER_COMPLETED) {
          int result = transfer.status();
          if (result != LibUsb.TRANSFER_CANCELLED) {
            logger.severe(MessageFormat.format("[USBSID] Warning: transfer out interrupted with status {0}\r", result));
            out_ok = false;
            noteOutError(result == LibUsb.TRANSFER_NO_DEVICE);
          }
          out_pending = false;
          return;
        }
        noteOutOk();
        if (transfer.actualLength() != len_out_buffer) {
          logger.warning(MessageFormat.format("[USBSID] Sent data length {0} is different from the defined buffer length: {1} or actual length {2}\r", transfer.length(), 64, transfer.actualLength()));
        }
        out_pending = false;
      }
    };

  }

  public static boolean isOpen()
  {
    return us_isOpen;
  }

  /**
   * @return true when the device is unplugged or OUT transfers keep failing,
   *         close and reopen it in that case
   */
  public static boolean isDeviceLost()
  {
    return us_deviceLost;
  }

  /**
   * Tell why the last open failed.
   *
   * @return libusb error code such as LibUsb.ERROR_BUSY, 0 without a USB error
   */
  public static int getopenerror_USBSID()
  {
    return us_openError;
  }

  /* Count of failed OUT transfers since start */
  static long outErrorCount()
  {
    return us_outErrors;
  }

  static synchronized void resetLinkState()
  {
    us_deviceLost = false;
    us_outFailures = 0;
  }

  static synchronized void noteOutOk()
  {
    us_outFailures = 0;
  }

  static synchronized void noteOutError(boolean noDevice)
  {
    us_outErrors++;
    us_outFailures++;
    if (noDevice || us_outFailures >= MAX_OUT_FAILURES) noteDeviceGone();
  }

  static synchronized void noteDeviceGone()
  {
    if (!us_deviceLost) logger.severe("[USBSID] Device lost, close and open the device again");
    us_deviceLost = true;
  }

  public static boolean isWinblows()
  {
    final String OS = System.getProperty("os.name").toLowerCase();
    return OS.contains("win");
  }

  private static void setDriverType()
  {
    if (!isWinblows()) {
      us_isUSBX = true;  /* Perfect for Linux! but no worky on poor Winblows */
    } else {
      us_isLIBUSB = true;  /* Winblows fallback */
      us_useUsbDk = true;
      us_isLIBUSBvdr = false;
    }
  }

  /* Board selection helpers, no USB access */

  /* Read usb4java-javax device id value: getBusNumber or getPortNumber */
  static int usbxIdValue(Object dev, String getter)
    throws ReflectiveOperationException
  {
    final java.lang.reflect.Method getId = dev.getClass().getMethod("getId");
    getId.setAccessible(true);
    final Object id = getId.invoke(dev);
    final java.lang.reflect.Method value = id.getClass().getMethod(getter);
    value.setAccessible(true);
    return ((Number) value.invoke(id)).intValue();
  }

  /* Return libusb handle of a usb4java-javax device, opens it when closed */
  static DeviceHandle usbxHandle(Object dev)
    throws ReflectiveOperationException
  {
    final java.lang.reflect.Method open = dev.getClass().getMethod("open");
    open.setAccessible(true);
    return (DeviceHandle) open.invoke(dev);
  }

  /* Close usb4java-javax device, no-op without open handle */
  static void usbxClose(Object dev)
    throws ReflectiveOperationException
  {
    final java.lang.reflect.Method close = dev.getClass().getMethod("close");
    close.setAccessible(true);
    close.invoke(dev);
  }

  /* Return sysfs device name "bus-port.port", empty without bus or path */
  static String sysfsName(int bus, List<Integer> path)
  {
    if (bus <= 0 || path.isEmpty()) return "";
    final StringBuilder name = new StringBuilder().append(bus).append('-');
    for (int i = 0; i < path.size(); i++) {
      if (i > 0) name.append('.');
      name.append(path.get(i));
    }
    return name.toString();
  }

  /**
   * Read a string attribute of a device below a sysfs USB device directory.
   *
   * @param root sysfs USB device directory
   * @param bus USB bus number
   * @param path root first port numbers
   * @param address expected device number on its bus
   * @param attribute file name, "serial" or "product"
   * @return attribute value, null when missing, unreadable or of another device
   */
  static String readSysfsString(Path root, int bus, List<Integer> path,
    int address, String attribute)
  {
    final String name = sysfsName(bus, path);
    if (name.isEmpty()) return null;
    final Path dir = root.resolve(name);
    try {
      if (Integer.parseInt(readLine(dir.resolve("devnum"))) != (address & 0xFF)) return null;
      return cleanString(readLine(dir.resolve(attribute)));
    } catch (IOException | NumberFormatException e) {
      return null;
    }
  }

  /* Read a one line sysfs file without its line end */
  private static String readLine(Path file)
    throws IOException
  {
    return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
  }

  /* Convert board to root port numbers into root first path, port 0 marks
     bus root hub */
  static List<Integer> portPathFromChain(List<Integer> chain)
  {
    final List<Integer> path = new ArrayList<Integer>();
    for (int i = chain.size() - 1; i >= 0; i--) {
      final int port = chain.get(i) & 0xFF;
      if (port != 0) path.add(port);
    }
    return path;
  }

  /* Order by bus, then port path, shorter prefix first */
  static int compareLocation(int busA, List<Integer> pathA, int busB, List<Integer> pathB)
  {
    if (busA != busB) return Integer.compare(busA, busB);
    final int common = Math.min(pathA.size(), pathB.size());
    for (int i = 0; i < common; i++) {
      final int order = Integer.compare(pathA.get(i), pathB.get(i));
      if (order != 0) return order;
    }
    return Integer.compare(pathA.size(), pathB.size());
  }

  /* Sort by location and number entries */
  static List<DeviceInfo> sortDevices(List<DeviceInfo> found)
  {
    final List<DeviceInfo> sorted = new ArrayList<DeviceInfo>(found);
    sorted.sort((a, b) -> compareLocation(a.bus, a.portPath, b.bus, b.portPath));
    for (int i = 0; i < sorted.size(); i++) {
      final DeviceInfo d = sorted.get(i);
      sorted.set(i, new DeviceInfo(d.serial, d.product, d.bus, d.portPath, i));
    }
    return Collections.unmodifiableList(sorted);
  }

  /* Match case insensitive, empty or missing serial never matches */
  static boolean serialMatches(String wanted, String serial)
  {
    return wanted != null && !wanted.isEmpty() && wanted.equalsIgnoreCase(serial);
  }

  /**
   * Pick board to open.
   *
   * @param found matching devices in device list order
   * @param order location order, used for index target
   * @param serialOf serial reader, called per device until serial match
   * @param serial wanted serial, empty for none
   * @param index wanted index, negative for none, ignored with serial
   * @return target, null when absent
   */
  static <T> T selectDevice(List<T> found, Comparator<? super T> order,
    Function<? super T, String> serialOf, String serial, int index)
  {
    if (serial != null && !serial.isEmpty()) {
      for (T dev : found) {
        if (serialMatches(serial, serialOf.apply(dev))) return dev;
      }
      return null;
    }
    if (index >= 0) {
      if (index >= found.size()) return null;
      final List<T> sorted = new ArrayList<T>(found);
      sorted.sort(order);
      return sorted.get(index);
    }
    return found.isEmpty() ? null : found.get(0);
  }

  /* Check target support of javax.usb path: serial or none */
  static boolean usbxTargetSupported(String serial, int index)
  {
    return (serial != null && !serial.isEmpty()) || index < 0;
  }

  /* Predict backend of following open, driver flags unchanged */
  static boolean usbxSelected(boolean overridden, boolean usbx, boolean windows)
  {
    return overridden ? usbx : !windows;
  }

  /* Cut descriptor string at first NUL */
  static String cleanString(String text)
  {
    if (text == null) return "";
    final int end = text.indexOf(0);
    return (end < 0) ? text : text.substring(0, end);
  }

  private static void logNotFound(String serial, int index)
  {
    if (!serial.isEmpty()) {
      logger.warning("[USBSID] No USBSID-Pico with serial " + serial + " found");
    } else if (index >= 0) {
      logger.warning("[USBSID] No USBSID-Pico with index " + index + " found");
    } else {
      logger.warning("[USBSID] USBSID-Pico not found");
    }
  }

  /* Public woohah */

  /**
   * List attached boards, sorted by bus and port path. Uses backend set with
   * setdriver_USBSID(), platform default otherwise. Open board and driver
   * settings stay untouched.
   *
   * <p>Opens and closes each board to read serial and product strings, claims no
   * interface. Boards in use by other programs may be affected. Unreadable
   * strings are listed empty.
   *
   * <p>Call setdriver_USBSID() first if following open uses non-default driver
   * (Windows default: UsbDk).
   *
   * @return unmodifiable list, empty without board or on failure
   */
  public static List<DeviceInfo> enumerate_USBSID()
  {
    return sortDevices(usbxSelected(us_overrideDriver, us_isUSBX, isWinblows())
      ? USBX.enumerateX() : USBL.enumerateL());
  }

  /**
   * Select board to open by serial number, case insensitive. Applies to every
   * following open until changed, wins over target index. Open fails without
   * matching board.
   *
   * @param serial serial number, empty or null for no serial target
   */
  public static void settargetserial_USBSID(String serial)
  {
    us_targetSerial = (serial == null) ? "" : serial;
  }

  /**
   * Select board to open by DeviceInfo index. Applies to every following open
   * until changed, ignored while target serial is set. Open fails on index out
   * of range. Index counts boards attached at open time.
   *
   * <p>libusb drivers only: usbx fails to open with index target and no serial.
   *
   * @param index 0 or higher, negative for no index target
   */
  public static void settargetindex_USBSID(int index)
  {
    us_targetIndex = (index < 0) ? -1 : index;
  }

  /**
   * @return serial number of open board, empty when closed or unreadable
   */
  public static String getserial_USBSID()
  {
    return us_isOpen ? us_openedSerial : "";
  }

  public static void setdriver_USBSID(String driver)
  {
    switch (driver) {
      case "usbx":
        us_isUSBX = true;
        break;
      case "libusb":
        us_isLIBUSB = true;
        us_useUsbDk = true;
        us_isLIBUSBvdr = false;
        break;
      case "libusb-winusb":
        us_isLIBUSB = true;
        us_useUsbDk = false;
        us_isLIBUSBvdr = false;
        break;
      case "libusb-vendor":
        us_isLIBUSB = true;
        us_useUsbDk = false;
        us_isLIBUSBvdr = true;
        break;
      default:
        us_isUSBX = true;
        break;
    }
    us_overrideDriver = true;
  }

  public static void open_USBSID()
  {
    if (!us_overrideDriver) setDriverType();
    resetLinkState();
    us_openedSerial = "";
    us_openError = 0;
    if (us_isUSBX) {
      try {
        USBX.openUSBX();
      } catch (UsbException UE) {
        if (UE instanceof UsbPlatformException) {
          us_openError = ((UsbPlatformException)UE).getErrorCode();
        }
        logger.warning("[USBSID] Exception occured: " + UE);
        UE.printStackTrace();
      }
    } else if (us_isLIBUSB) {
      try {
        USBL.openLIBUSB();
      } catch (LibUsbException LUE) {
        us_openError = LUE.getErrorCode();
        logger.warning("[USBSID] Exception occured: " + LUE);
        LUE.printStackTrace();
      }
    }
  }

  public static void close_USBSID()
  {
    sendCommand(Cmd.RESET_SID.get(), (byte)0x0);
    if (us_isUSBX) {
      try {
        USBX.closeUSBX();
      } catch (UsbException UE) {
        logger.warning("[USBSID] Exception occured: " + UE);
        UE.printStackTrace();
      }
    } else if (us_isLIBUSB) {
      try {
        USBL.closeLIBUSB();
      } catch (LibUsbException LUE) {
        logger.warning("[USBSID] Exception occured: " + LUE);
        LUE.printStackTrace();
      }
    }
    us_openedSerial = "";
  }

  /**
   * Send a packet without waiting for completion. Transfer errors are logged
   * and counted, see isDeviceLost().
   *
   * @param buffer packet, at most 64 bytes
   */
  public static void asyncWrite(byte[] buffer)
  {
    writeOut(buffer);
  }

  /**
   * Like asyncWrite() with a result, does not throw.
   *
   * @param buffer packet, at most 64 bytes
   * @return true when the packet is accepted for transfer, a later completion
   *         error shows in isDeviceLost()
   */
  public static boolean tryAsyncWrite(byte[] buffer)
  {
    try {
      return writeOut(buffer);
    } catch (RuntimeException E) {
      logger.warning("[USBSID] Exception occured: " + E);
      noteOutError(false);
    }
    return false;
  }

  private static boolean writeOut(byte[] buffer)
  {
    final Predicate<byte[]> sink = us_testSink;
    if (sink != null) {
      if (!sink.test(buffer)) return false;
      final Function<byte[], BooleanSupplier> completion = us_testCompletion;
      if (completion != null) trackInflight(completion.apply(buffer), packetCycles(buffer));
      return true;
    }
    if (us_isUSBX) {
      try {
        return USBX.asyncWriteX(buffer);
      } catch (UsbException UE) {
        logger.warning("[USBSID] Exception occured: " + UE);
        UE.printStackTrace();
        noteOutError(false);
      }
    } else if (us_isLIBUSB) {
      try {
        return USBL.asyncWriteL(buffer);
      } catch (LibUsbException LUE) {
        logger.warning("[USBSID] Exception occured: " + LUE);
        LUE.printStackTrace();
        noteOutError(LUE.getErrorCode() == LibUsb.ERROR_NO_DEVICE);
      }
    }
    return false;
  }

  /* Wait until all accepted writes completed, false on timeout or error */
  static boolean awaitWrites(int timeout_ms)
  {
    if (us_testSink != null) return true;
    if (us_isUSBX) return USBX.awaitOutX(timeout_ms);
    if (us_isLIBUSB) return USBL.awaitOutL(timeout_ms);
    return false;
  }

  /**
   * Sum cycle delays of a cycled write packet: board play time of it.
   *
   * @param packet OUT packet, header byte first
   * @return SID clock cycles, 0 for other packet types
   */
  static long packetCycles(byte[] packet)
  {
    if (packet == null || packet.length < 1) return 0;
    if (((packet[0] & 0xFF) >> 6) != Cmd.CYCLED_WRITE.get()) return 0;
    final int end = Math.min(1 + (packet[0] & 0x3F), packet.length);
    long cycles = 0;
    for (int i = 1; i + 3 < end; i += 4) {
      cycles += ((packet[i + 2] & 0xFF) << 8) | (packet[i + 3] & 0xFF);
    }
    return cycles;
  }

  /* Set OUT play time limit in flight, in ms, 0 allows MIN_INFLIGHT_PACKETS */
  static void setMaxInflightMs(int ms)
  {
    us_maxInflightCycles = (long)Math.max(0, ms) * CYCLES_PER_MS;
  }

  private static void trackInflight(BooleanSupplier done, long cycles)
  {
    us_submitLock.lock();
    try {
      us_inflight.addLast(new InFlight(done, cycles));
      us_inflightCycles += cycles;
    } finally {
      us_submitLock.unlock();
    }
  }

  private static void clearInflight()
  {
    us_submitLock.lock();
    try {
      us_inflight.clear();
      us_inflightCycles = 0;
    } finally {
      us_submitLock.unlock();
    }
  }

  /* Drop completed packets, oldest first, return true when one more fits */
  private static boolean inflightRoom()
  {
    us_submitLock.lock();
    try {
      InFlight head;
      while ((head = us_inflight.peekFirst()) != null && head.done.getAsBoolean()) {
        us_inflight.removeFirst();
        us_inflightCycles -= head.cycles;
      }
      final int count = us_inflight.size();
      return count < MIN_INFLIGHT_PACKETS
        || (count < MAX_INFLIGHT_PACKETS && us_inflightCycles < us_maxInflightCycles);
    } finally {
      us_submitLock.unlock();
    }
  }

  /** @return asynchronous OUT packets not completed yet */
  static int inflightCount()
  {
    inflightRoom();
    us_submitLock.lock();
    try {
      return us_inflight.size();
    } finally {
      us_submitLock.unlock();
    }
  }

  /**
   * Wait until one more OUT packet fits in flight limit. Return at once
   * on a lost device.
   *
   * @param cancel polled while waiting, true stops waiting
   * @return true when a packet may be sent, false when cancelled
   */
  static boolean waitOutSlot(BooleanSupplier cancel)
  {
    while (!isDeviceLost() && !inflightRoom()) {
      if (cancel.getAsBoolean()) return false;
      LockSupport.parkNanos(SLOT_POLL_NS);
    }
    return true;
  }

  /**
   * Drop OUT packets queued for transfer. A packet on wire completes.
   *
   * @param timeout_ms wait for submit lock and a pending transfer, in ms
   * @return true when nothing is left in flight, false on timeout or failure
   */
  static boolean discardOut(int timeout_ms)
  {
    if (us_testSink != null) {
      clearInflight();
      return true;
    }
    if (!us_isOpen) {
      clearInflight();
      return true;
    }
    if (us_isUSBX) return USBX.discardX(timeout_ms);
    if (us_isLIBUSB) return USBL.discardL(timeout_ms);
    return true;
  }

  public static void syncWrite(byte[] buffer)
  {
    if (us_isUSBX) {
      try {
        USBX.syncWriteX(buffer);
      } catch (UsbException UE) {
        logger.warning("[USBSID] Exception occured: " + UE);
        UE.printStackTrace();
      }
    } else if (us_isLIBUSB) {
      try {
        USBL.syncWriteL(buffer);
      } catch (LibUsbException LUE) {
        logger.warning("[USBSID] Exception occured: " + LUE);
        LUE.printStackTrace();
      }
    }
  }

  public static byte[] syncRead(byte[] buffer, int len)
  {
    return syncRead(buffer, len, 0);
  }

  /**
   * Write a buffer and read the reply.
   *
   * @param buffer request bytes
   * @param len reply length in bytes
   * @param timeout_ms reply timeout in ms, 0 or less selects the default
   *        (libusb 2 s, javax.usb 10 s)
   * @return len bytes, zero filled after a short reply, null when the javax.usb
   *         path fails or times out and when a request lock stays busy
   * @throws RuntimeException when the libusb path fails or times out
   */
  public static byte[] syncRead(byte[] buffer, int len, int timeout_ms)
  {
    final byte[] r = syncReadActual(buffer, len, timeout_ms);
    return (r == null) ? null : Arrays.copyOf(r, len);
  }

  /**
   * Like syncRead() with the received length: a short reply returns a shorter
   * array. Request and reply pairs run one at a time.
   *
   * @param buffer request bytes
   * @param len maximum reply length in bytes
   * @param timeout_ms reply timeout in ms, 0 or less selects the default
   * @return received bytes, see syncRead() for failures
   */
  public static byte[] syncReadActual(byte[] buffer, int len, int timeout_ms)
  {
    final int wait_ms = (timeout_ms > 0) ? timeout_ms
      : (us_isUSBX ? USBX_REPLY_TIMEOUT_MS : USBL.timeout);
    try {
      if (!us_requestLock.tryLock()
          && !us_requestLock.tryLock((long)wait_ms + LOCK_SLACK_MS, TimeUnit.MILLISECONDS)) {
        logger.warning("[USBSID] Another request is pending, read skipped");
        return null;
      }
    } catch (InterruptedException IE) {
      Thread.currentThread().interrupt();
      return null;
    }
    try {
      if (us_isUSBX) {
        try {
          return USBX.syncReadX(buffer, len, wait_ms);
        } catch (UsbException UE) {
          logger.warning("[USBSID] Exception occured: " + UE);
          UE.printStackTrace();
        }
      } else if (us_isLIBUSB) {
        try {
          return USBL.syncReadL(buffer, len, wait_ms);
        } catch (LibUsbException LUE) {
          throw new RuntimeException("[USBSID] syncRead failed: " + LUE.getMessage() + " (libusb error " + LUE.getErrorCode() + ")", LUE);
        }
      }
      return null;
    } finally {
      us_requestLock.unlock();
    }
  }

  public static void sendCommand(byte command, Byte...subcommands)
  { /* Ignores all extra subcommands if more then 1 is supplied */
    Byte subcommand = subcommands.length > 0 ? subcommands[0] : 0;
    byte[] message = new byte[3];
    message[0] = (byte)((Cmd.COMMAND.get() << 6) | (command)); /* config command */
    message[1] = (byte)subcommand;
    syncWrite(message);
  }

  public static void sendConfigCommand(
    int command,
    Byte...args)
  {
    Byte a = args.length > 0 ? args[0] : 0;
    Byte b = args.length > 1 ? args[1] : 0;
    Byte c = args.length > 2 ? args[2] : 0;
    Byte d = args.length > 3 ? args[3] : 0;

    byte[] message = new byte[6];
    message[0] = (byte) ((Cmd.COMMAND.get() << 6) | Cmd.CONFIG.get()); /* config command */
    message[1] = (byte) (command);
    message[2] = (byte) (a);
    message[3] = (byte) (b);
    message[4] = (byte) (c);
    message[5] = (byte) (d);
    syncWrite(message);
  }

  public static byte[] rwConfigCommand(
    int command,
    int len,
    Byte...args)
  {
    Byte a = args.length > 0 ? args[0] : 0;
    Byte b = args.length > 1 ? args[1] : 0;
    Byte c = args.length > 2 ? args[2] : 0;
    Byte d = args.length > 3 ? args[3] : 0;
    byte[] message = new byte[6];
    message[0] = (byte) ((Cmd.COMMAND.get() << 6) | Cmd.CONFIG.get()); /* config command */
    message[1] = (byte) (command);
    message[2] = (byte) (a);
    message[3] = (byte) (b);
    message[4] = (byte) (c);
    message[5] = (byte) (d);
    byte[] result = null;
    result = syncRead(message, len);
    return result;
  }

  /**
   * Send a config command and read its reply with a reply timeout.
   *
   * @param command config sub command, byte 1
   * @param len reply length in bytes
   * @param timeout_ms reply timeout in ms
   * @param args bytes 2 to 5 of the request
   * @return reply bytes, see syncRead()
   */
  public static byte[] rwConfigCommandTimeout(
    int command,
    int len,
    int timeout_ms,
    Byte...args)
  {
    return syncRead(configMessage(command, args), len, timeout_ms);
  }

  /**
   * Like rwConfigCommandTimeout() with the received length.
   *
   * @param command config sub command, byte 1
   * @param len maximum reply length in bytes
   * @param timeout_ms reply timeout in ms
   * @param args bytes 2 to 5 of the request
   * @return received bytes, see syncReadActual()
   */
  public static byte[] rwConfigCommandActual(
    int command,
    int len,
    int timeout_ms,
    Byte...args)
  {
    return syncReadActual(configMessage(command, args), len, timeout_ms);
  }

  /* 6 byte config command packet, missing args are 0 */
  private static byte[] configMessage(int command, Byte...args)
  {
    byte[] message = new byte[6];
    message[0] = (byte) ((Cmd.COMMAND.get() << 6) | Cmd.CONFIG.get()); /* config command */
    message[1] = (byte) (command);
    for (int i = 0; i < 4; i++) {
      message[2 + i] = (args.length > i) ? (byte) args[i] : 0;
    }
    return message;
  }

}
