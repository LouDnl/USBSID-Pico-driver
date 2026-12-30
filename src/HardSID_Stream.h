/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * HardSID_Stream.h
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

#ifndef _HARDSID_STREAM_H_
#define _HARDSID_STREAM_H_

#include <array>
#include <cstddef>
#include <cstdint>
#include <deque>


namespace HardSID_NS
{

static const uint32_t HS_CLOCK_HZ = 1000000;  /* Fixed clock of delays and SIDs */
static const uint32_t HS_PAL_HZ   = 985248;
static const uint32_t HS_NTSC_HZ  = 1022727;

enum {
  HS_PACKAGE_SIZE   = 512,
  HS_CHIPS          = 4,
  HS_LAST_REG       = 0x18,     /* Registers above control a socket, never sent */
  HS_WRITE_CYCLES   = 6,        /* Minimum distance of two writes */
  HS_DELAY_LOW      = 0xEE,
  HS_DELAY_HIGH     = 0xEF,
};

enum Model : uint8_t {
  HS_4U,                        /* Four sockets, all usable at once */
  HS_UPLAY,                     /* Two sockets, a relay connects one of them, chip 0 */
};

/* One USB package, cycles is the sum of its delays */
struct Package {
  std::array<uint8_t, HS_PACKAGE_SIZE> data;
  uint32_t cycles;
};

/**
 * @brief Convert SID writes to HardSID 4U and UPlay packages, does no USB
 *
 * A package holds words of two bytes: [data, chip << 5 | reg] on a 4U, [data, 0x80 | reg] on a UPlay
 * or [count, delay command]
 * Delays are rescaled from the tune clock to 1 MHz and voice frequencies to keep their pitch
 * Envelope speed cannot be corrected, PAL is 1.5 percent fast and NTSC 2.2 percent slow
 * FF FF is an escape prefix and never used as padding
 */
class HardSID_Stream {
  public:

    explicit HardSID_Stream(uint32_t clock_hz = HS_PAL_HZ, Model model = HS_4U) : clock_(clock_hz), model_(model) {}

    /** @brief Set the clock of the tune in Hz */
    void SetClock(uint32_t clock_hz) { if (clock_hz) clock_ = clock_hz; }
    uint32_t Clock(void) const { return clock_; }

    /** @brief Stretch all delays by a factor, 1.0 is unchanged */
    void SetStretch(double stretch) { stretch_ = stretch; }

    /** @brief Add one SID write, cycles is the delay before it in tune clock cycles
     * Drops unknown chips and registers above 0x18, their delay moves to the next write */
    void Write(int chip, uint8_t reg, uint8_t val, uint32_t cycles);

    /** @brief Add writes that zero every register of the chips in a bit mask */
    void Clear(unsigned chipmask);

    /** @brief UPlay: connect a socket (0 or 1) and power its SID up, takes 210 ms and loses all registers */
    void SelectSocket(int socket);
    /** @brief UPlay: mute and power the SID down */
    void PowerDown(void);

    /** @brief Pad and close the open package, no-op when empty */
    void Flush(void);

    /** @brief Delay cycles in the open package and in finished ones */
    uint32_t PendingCycles(void) const { return open_cycles_ + ready_cycles_; }
    bool Empty(void) const { return used_ == 0 && ready_.empty(); }

    bool HasPackage(void) const { return !ready_.empty(); }
    Package TakePackage(void);

    /** @brief Package of zero delays */
    static Package Silence(void);

  private:

    void Word(uint8_t data, uint8_t command);
    void Delay(double cycles);
    void Register(int chip, uint8_t reg, uint8_t val);

    uint32_t clock_;
    Model model_;
    double stretch_ = 1.0;
    double debt_ = 0.0;                       /* Device cycles left to spend */
    std::array<uint8_t, HS_PACKAGE_SIZE> open_{};
    size_t used_ = 0;
    uint32_t open_cycles_ = 0;
    uint32_t ready_cycles_ = 0;
    std::deque<Package> ready_;
    int32_t tune_[HS_CHIPS][3] = {};          /* Frequency written by the tune */
    int32_t sent_[HS_CHIPS][3] = {{-1, -1, -1}, {-1, -1, -1}, {-1, -1, -1}, {-1, -1, -1}};
};

} /* HardSID_NS */

#endif /* _HARDSID_STREAM_H_ */
