/*
 * USBSID-Pico is a RPi Pico (RP2040/RP2350) based board for interfacing one
 * or two MOS SID chips and/or hardware SID emulators over (WEB)USB with your
 * computer, phone or ASID supporting player.
 *
 * HardSID_Stream.cpp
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

#ifdef USBSID_HARDSID

#include "HardSID_Stream.h"

#include <algorithm>
#include <cstring>

using namespace HardSID_NS;


/* Cycles of the word at offset i, 0 when it is no delay */
static uint32_t WordCycles(const std::array<uint8_t, HS_PACKAGE_SIZE> & data, size_t i)
{
  if (data[i + 1] == HS_DELAY_HIGH) return (uint32_t)data[i] << 8;
  return data[i + 1] == HS_DELAY_LOW ? data[i] : 0;
}

void HardSID_Stream::Word(uint8_t data, uint8_t command)
{
  open_[used_] = data;
  open_[used_ + 1] = command;
  open_cycles_ += WordCycles(open_, used_);
  used_ += 2;
  if (used_ == HS_PACKAGE_SIZE) Flush();
}

void HardSID_Stream::Delay(double cycles)
{
  debt_ += cycles;
  uint32_t out = (uint32_t)std::max((double)HS_WRITE_CYCLES, debt_ + 0.5);
  debt_ -= out;
  while (out > 0) {
    uint32_t part = std::min<uint32_t>(out, 0xFFFF);
    out -= part;
    if (part >> 8) Word((uint8_t)(part >> 8), HS_DELAY_HIGH);
    if (part & 0xFF) Word((uint8_t)part, HS_DELAY_LOW);
  }
}

void HardSID_Stream::Register(int chip, uint8_t reg, uint8_t val)
{
  Word(val, (uint8_t)(model_ == HS_UPLAY ? 0x80 | reg : chip << 5 | reg));
}

void HardSID_Stream::Write(int chip, uint8_t reg, uint8_t val, uint32_t cycles)
{
  double scaled = (double)cycles * HS_CLOCK_HZ / clock_ * stretch_;
  if (chip < 0 || chip >= (model_ == HS_UPLAY ? 1 : (int)HS_CHIPS) || reg > HS_LAST_REG) {
    debt_ += scaled;
    return;
  }
  Delay(scaled);
  if (clock_ == HS_CLOCK_HZ || reg >= 21 || reg % 7 > 1) {
    Register(chip, reg, val);
    return;
  }

  /* Rescale the 16 bit frequency, send its other half too when that changed */
  const int voice = reg / 7, high = reg % 7;
  int32_t & tune = tune_[chip][voice];
  int32_t & sent = sent_[chip][voice];
  tune = high ? (val << 8 | (tune & 0xFF)) : ((tune & 0xFF00) | val);
  const int32_t freq = std::min<int32_t>(0xFFFF, (int32_t)((double)tune * clock_ / HS_CLOCK_HZ + 0.5));
  const uint8_t part[2] = {(uint8_t)freq, (uint8_t)(freq >> 8)};
  const int other = 1 - high;
  Register(chip, reg, part[high]);
  if (sent < 0 || ((sent >> (8 * other)) & 0xFF) != part[other]) {
    Delay(0);
    Register(chip, (uint8_t)(voice * 7 + other), part[other]);
  }
  sent = freq;
}

void HardSID_Stream::Clear(unsigned chipmask)
{
  for (int chip = 0; chip < HS_CHIPS; chip++) {
    if (!(chipmask & (1u << chip))) continue;
    for (int reg = 0; reg <= HS_LAST_REG; reg++) {
      Delay(HS_WRITE_CYCLES);
      Register(chip, (uint8_t)reg, 0);
    }
    for (int voice = 0; voice < 3; voice++) {
      tune_[chip][voice] = 0;
      sent_[chip][voice] = -1;
    }
  }
}

/* Power and relay control of the UPlay */
enum {
  UPLAY_POWER       = 0xF0,     /* Register: 6 mute, 7 5V off, 4 5V on with reset, 2 end reset and unmute */
  UPLAY_RELAY_1     = 0xA0,
  UPLAY_RELAY_2     = 0xC0,
  UPLAY_RELAY_OFF   = 0x80,     /* Ends the relay pulse */
};

void HardSID_Stream::SelectSocket(int socket)
{
  if (model_ != HS_UPLAY) return;
  Delay(HS_WRITE_CYCLES);
  Word(6, UPLAY_POWER);
  Delay(60000);
  Word(7, UPLAY_POWER);
  Delay(30000);
  Word(0, socket == 1 ? UPLAY_RELAY_2 : UPLAY_RELAY_1);
  Delay(30000);
  Word(0, UPLAY_RELAY_OFF);
  Delay(30000);
  Word(4, UPLAY_POWER);
  Delay(60000);
  Word(2, UPLAY_POWER);
}

void HardSID_Stream::PowerDown(void)
{
  if (model_ != HS_UPLAY) return;
  Delay(5000);
  Word(6, UPLAY_POWER);
  Delay(60000);
  Word(7, UPLAY_POWER);
}

void HardSID_Stream::Flush(void)
{
  if (used_ == 0) return;
  Package package;
  package.cycles = open_cycles_;

  /* A word takes the device about 1.3 cycles, the longest delay hides the time of padding before it */
  size_t at = used_;
  uint32_t longest = 0;
  for (size_t i = 0; i < used_; i += 2) {
    const uint32_t cycles = WordCycles(open_, i);
    if (cycles > longest) {
      longest = cycles;
      at = i;
    }
  }
  const size_t gap = HS_PACKAGE_SIZE - used_;
  std::memcpy(&package.data[0], &open_[0], at);
  for (size_t i = 0; i < gap; i += 2) {
    package.data[at + i] = 0;
    package.data[at + i + 1] = HS_DELAY_LOW;
  }
  if (at < used_) std::memcpy(&package.data[at + gap], &open_[at], used_ - at);

  ready_.push_back(package);
  ready_cycles_ += open_cycles_;
  used_ = 0;
  open_cycles_ = 0;
}

Package HardSID_Stream::TakePackage(void)
{
  Package package = ready_.front();
  ready_.pop_front();
  ready_cycles_ -= package.cycles;
  return package;
}

Package HardSID_Stream::Silence(void)
{
  Package package;
  package.cycles = 0;
  for (size_t i = 0; i < HS_PACKAGE_SIZE; i += 2) {
    package.data[i] = 0;
    package.data[i + 1] = HS_DELAY_LOW;
  }
  return package;
}

#endif /* USBSID_HARDSID */
