/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * HardSID.h
 * This file is part of USBSID-Pico-driver (https://github.com/LouDnl/USBSID-Pico-driver)
 * File author: LouD
 *
 * HardSID 4U protocol by Jonas Thulin (hardsid4u, MIT, see LICENSE-hardsid4u),
 * timing measurements by Thomas Jansson (SID Factory II)
 *
 * USBSID-Pico-driver
 * Copyright (C) 2024-2026  LouD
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
 */

#ifndef _HARDSID_H_
#define _HARDSID_H_

#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>

#include "HardSID_Stream.h"

struct libusb_context;
struct libusb_device_handle;


namespace HardSID_NS
{

enum {
  HS_VENDOR_ID      = 0x6581,
  HS_PRODUCT_4U     = 0x8580,
  HS_PRODUCT_UPLAY  = 0x8581,
};

/**
 * @brief Play SID writes on one HardSID 4U or UPlay, built with USBSID_HARDSID defined
 *
 * Writes go into a queue, a thread converts them and keeps the device buffer filled
 * The device plays a package only when the next one arrived, a package of zero delays
 * pushes the last one out when no writes follow
 * A caller clock that runs slightly slower or faster than the device drains or fills the
 * buffer, delays are stretched by at most 1.5 percent to keep it level
 */
class HardSID_Class {
  public:

    struct Settings {
      Model model = HS_4U;
      int socket = 0;               /* UPlay: socket to play on, 0 or 1 */
      uint32_t clock_hz = HS_PAL_HZ;
      int cushion_ms = 60;          /* Writes buffered before playback starts, also the latency */
      double max_stretch = 0.015;   /* 0 disables tempo correction */
    };

    struct Stats {
      uint64_t writes = 0;
      uint64_t packages = 0;
      uint32_t starts = 0;          /* Playback started from an empty device */
      uint32_t underruns = 0;       /* Device ran empty while writes were waiting */
      double buffered_ms = 0;       /* Smoothed buffer level */
      double stretch = 1.0;
    };

    HardSID_Class() = default;
    ~HardSID_Class() { Close(); }

    HardSID_Class(const HardSID_Class &) = delete;
    HardSID_Class & operator=(const HardSID_Class &) = delete;

    /** @brief Count attached devices of a model, none are opened */
    static int Count(Model model = HS_4U);

    /** @brief Open the n-th attached device of settings.model, clear all chips and verify that it plays
     * Returns false on failure, see Error() */
    bool Open(int index, const Settings & settings);
    bool Open(int index = 0) { return Open(index, Settings()); }

    /** @brief Play what is queued, clear all chips and release the device */
    void Close(void);

    /** @brief True while the device accepts writes, false after a USB error or a stall */
    bool IsOpen(void);
    std::string Error(void);

    /** @brief Queue a write, chip is 0 ~ 3 (socket number - 1) on a 4U and 0 on a UPlay, cycles is the time since the previous write
     * Blocks while more than two cushions wait to be played, returns false when the device is gone */
    bool Write(int chip, uint8_t reg, uint8_t val, uint32_t cycles);

    /** @brief False when the next Write() blocks */
    bool HasRoom(void);

    /** @brief Last written value, the devices have no SID reads */
    uint8_t Read(int chip, uint8_t reg);

    /** @brief Clear all chips behind the queued writes */
    void Reset(void);

    /** @brief Hold the volume of all chips at 0, unmute restores it */
    void SetMuted(bool muted);

    /** @brief Set the clock for following writes */
    void SetClock(uint32_t clock_hz);

    /** @brief Milliseconds buffered above (below when negative) the cushion, smoothed, 0 while nothing plays
     * A caller that waits a fraction of it extra per frame follows the device clock, delays are not stretched then */
    double Lead(void);

    Stats GetStats(void);

  private:

    enum ItemType : uint8_t { ITEM_WRITE, ITEM_CLEAR, ITEM_CLOCK };
    struct Item {
      ItemType type;
      uint8_t chip, reg, val;
      uint32_t arg;                 /* Cycles or clock */
    };
    struct Status { int play = 0, fill = 0, mode = 0; };

    /* Device thread or Open(), false (-1 for a count) after a failure, see error_ */
    bool Connect(int index);
    bool ReadStatus(Status & status);
    bool SendPackage(const Package & package);
    int PackagesInDevice(void);
    bool StartPlayMode(void);
    bool Probe(void);
    bool WaitPlayed(double timeout);
    bool Fail(const std::string & text);
    bool FailUsb(const char * what, int rc);

    unsigned Chips(void) const { return settings_.model == HS_UPLAY ? 0x1 : 0xF; }
    void Run(void);
    void Encode(const std::deque<Item> & items);
    bool Feed(void);
    bool Transmit(void);
    bool Poll(void);
    void Level(void);
    bool Finish(void);
    void Release(void);

    libusb_context * ctx_ = nullptr;
    libusb_device_handle * handle_ = nullptr;
    bool claimed_ = false;
    Settings settings_;
    std::thread thread_;

    std::mutex mutex_;              /* Guards the members of this block */
    std::condition_variable wake_;
    std::condition_variable room_;
    std::deque<Item> queue_;
    uint64_t queued_cycles_ = 0;
    uint64_t backlog_cycles_ = 0;   /* Taken from the queue, not played yet */
    bool open_ = false;
    bool stop_ = false;
    bool clean_ = true;
    bool muted_ = false;
    std::string error_;
    uint8_t shadow_[HS_CHIPS][32] = {};
    Stats stats_;
    double lead_ms_ = 0;

    /* Device thread */
    HardSID_Stream stream_;
    std::deque<uint32_t> inflight_; /* Cycles of the packages in the device, the last one is held back */
    double dry_at_ = 0;             /* Time the device has played all but the held package */
    double first_pending_ = 0;      /* Arrival of the oldest unsent write, 0 for none */
    double last_send_ = 0;
    double last_poll_ = 0;
    double window_start_ = 0;
    double skipped_ = 0;            /* Seconds of delay not played in this window */
    double level_ = 0;
    double last_level_ = 0;
    bool idle_ = true;
};

} /* HardSID_NS */

#endif /* _HARDSID_H_ */
