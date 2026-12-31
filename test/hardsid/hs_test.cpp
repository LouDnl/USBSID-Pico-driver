/* Usage: hs_test <case>, exit code 0 when every check passed
 * Case ci runs all cases that do not depend on exact timing */
#include <memory>
#include <string>
#include <vector>

#include "HardSID.h"
#include "USBSID.h"
/* The numbering test adds a USBSID-Pico to the lists of the manager */
#define private public
#include "USBSID_Manager.h"
#undef private
#include "fake_libusb.h"

#include <chrono>
#include <cstdio>
#include <cstring>
#include <functional>
#include <map>
#include <string>
#include <thread>

using namespace HardSID_NS;

static int failed = 0;

static void Check(bool ok, const char * what, const std::string & info = "")
{
  printf("%s %s%s%s\n", ok ? "PASS" : "FAIL", what, info.empty() ? "" : ": ", info.c_str());
  if (!ok) failed++;
}

static void Sleep(double s) { std::this_thread::sleep_for(std::chrono::duration<double>(s)); }

static HardSID_Class::Settings Setup(uint32_t clock, int cushion, double stretch = 0.015)
{
  HardSID_Class::Settings s;
  s.clock_hz = clock;
  s.cushion_ms = cushion;
  s.max_stretch = stretch;
  return s;
}

/* Feed 50 frames per second, speed is the caller's pace relative to its cycles */
static void Play(HardSID_Class & hs, double seconds, int per_frame, double speed, int first = 0)
{
  const int spread = 12;
  double at = SimNow();
  for (int frame = 0; frame < seconds * 50; frame++) {
    uint32_t used = 0;
    for (int i = 0; i < per_frame; i++) {
      const uint32_t cycles = i == 0 ? 20000 - (per_frame - 1) * spread : spread;
      used += cycles;
      hs.Write(1 + i % 2, 2, (uint8_t)(first + frame + i), (uint16_t)cycles);
    }
    at += used * 1e-6 / speed;
    Sleep(at - SimNow());
  }
}

static std::string GapText(void)
{
  std::string s = std::to_string(sim.gaps.size()) + " gaps";
  for (double g : sim.gaps) s += " " + std::to_string((int)(g * 1000)) + "ms";
  return s;
}

/* Skip the chip clears around the played content */
static std::vector<Played> Tune(void)
{
  std::vector<Played> out;
  for (const Played & p : sim.played) if (p.reg == 2) out.push_back(p);
  return out;
}

static void TestStream(void)
{
  std::map<std::string, std::vector<Played>> none;
  HardSID_Stream s(HS_PAL_HZ);
  uint64_t total = 0;
  for (int i = 0; i < 5000; i++) {
    s.Write(1, 4, 0xFF, 197);
    total += 197;
  }
  s.Flush();
  uint64_t sent = 0;
  bool escape = false, chip = true;
  int writes = 0;
  while (s.HasPackage()) {
    const Package p = s.TakePackage();
    sent += p.cycles;
    for (size_t i = 0; i < p.data.size(); i += 2) {
      escape |= p.data[i] == 0xFF && p.data[i + 1] == 0xFF;
      if (p.data[i + 1] < 0xE0) {
        writes++;
        chip &= p.data[i + 1] == (1 << 5 | 4) && p.data[i] == 0xFF;
      }
    }
  }
  const double want = total * 1e6 / HS_PAL_HZ;
  Check(sent > want - 2 && sent < want + 2, "PAL delays add up at 1 MHz", std::to_string(sent));
  Check(writes == 5000 && chip && !escape, "every write once, no FF FF");
  Check(s.Empty() && s.PendingCycles() == 0, "stream empty after taking all packages");

  /* Words of a short stream without padding */
  auto words = [](HardSID_Stream & in) {
    std::vector<std::pair<int, int>> out;
    in.Flush();
    while (in.HasPackage()) {
      const Package p = in.TakePackage();
      for (size_t i = 0; i < p.data.size(); i += 2)
        if (p.data[i] || p.data[i + 1] != HS_DELAY_LOW) out.push_back({p.data[i + 1], p.data[i]});
    }
    return out;
  };
  typedef std::vector<std::pair<int, int>> Words;
  HardSID_Stream f(HS_PAL_HZ);
  f.Write(0, 0, 0x34, 100);
  f.Write(0, 1, 0x12, 100);
  int freq = 0;
  for (auto & w : words(f)) {
    if (w.first == 0) freq = (freq & 0xFF00) | w.second;
    if (w.first == 1) freq = (freq & 0xFF) | w.second << 8;
  }
  Check(freq == (int)(0x1234 * 0.985248 + 0.5), "voice frequency keeps its pitch", std::to_string(freq));

  HardSID_Stream d(HS_CLOCK_HZ);
  d.Write(2, 0x1D, 0x53, 100);
  d.Write(4, 0x04, 0x11, 100);
  d.Write(2, 0x18, 0x0F, 100);
  Check(words(d) == Words({{HS_DELAY_HIGH, 1}, {HS_DELAY_LOW, 44}, {2 << 5 | 0x18, 0x0F}}),
        "control registers and unknown chips dropped, their delay kept");

  HardSID_Stream m(HS_CLOCK_HZ);
  m.Write(0, 4, 1, 0);
  m.Write(0, 4, 2, 1);
  m.Write(0, 4, 3, 30);
  Check(words(m) == Words({{HS_DELAY_LOW, 6}, {4, 1}, {HS_DELAY_LOW, 6}, {4, 2}, {HS_DELAY_LOW, 19}, {4, 3}}),
        "writes 6 cycles apart, later delay makes up for it");

  HardSID_Stream p(HS_CLOCK_HZ);
  p.Write(0, 4, 1, 50);
  p.Write(0, 4, 2, 1000);
  p.Flush();
  const Package k = p.TakePackage();
  Check(k.data[0] == 50 && k.data[4] == 0 && k.data[5] == HS_DELAY_LOW && k.data[509] == HS_DELAY_LOW && k.data[507] == HS_DELAY_HIGH,
        "padding sits before the longest delay");
}

static void TestOpen(void)
{
  HardSID_Class hs;
  auto refused = [&](const char * what, const char * text) {
    const bool ok = !hs.Open() && !hs.IsOpen() && hs.Error().find(text) != std::string::npos;
    Check(ok && !hs.Write(0, 4, 1, 10), what, hs.Error());
  };
  sim.present = false;
  Check(HardSID_Class::Count() == 0, "count 0 without a device");
  refused("missing device refused", "open");
  SimReset();
  sim.busy = true;
  refused("busy device refused", "claim");
  Check(sim.closed == 1 && sim.released == 0, "busy device closed again");
  SimReset();
  sim.mode = 0x01;
  refused("stopped device refused", "stopped");
  Check(sim.starts == 0 && sim.ring.empty(), "nothing sent to a stopped device");
  /* A stall of a busy host can hide missing delays, try again */
  for (int i = 0; i < 5; i++) {
    SimReset();
    sim.swallow = true;
    if (!hs.Open()) break;
    hs.Close();
  }
  Check(!hs.IsOpen() && hs.Error().find("skips") != std::string::npos, "device that skips delays refused", hs.Error());
  SimReset();
  Check(HardSID_Class::Count() == 1 && hs.Open() && hs.IsOpen(), "device opens", hs.Error());
  Check(sim.starts == 1, "one start block");
  hs.Close();
  Check(!hs.IsOpen() && sim.released == 1 && sim.closed == 1, "device released on close");
  Check(hs.Open() && sim.starts == 1, "no start block when already playing", hs.Error());
  hs.Write(3, 0x18, 0x0F, 10);
  Check(hs.Read(3, 0x18) == 0x0F && hs.Read(9, 0) == 0, "read returns the last write");
}

/* Play one tune and compare all writes */
/* A caller that follows the device clock needs no stretched delays */
static void Paced(int product)
{
  sim.product = product;
  USBSID_Manager m;
  m.SetHardSIDBuffer(60);
  if (!m.OpenAll({product == 0x8581 ? "hardsid:uplay" : "hardsid:4u:2"})) return Check(false, "open");
  Check(m.HardSIDLead() == 0, "no lead before playback");
  m.SetClockRateAll(HS_CLOCK_HZ, false);
  double at = SimNow(), low = 0, high = 0;
  for (int frame = 0; frame < 50 * 12; frame++) {
    for (int i = 0; i < 10; i++) m.WriteRingCycled(0, 2, (uint8_t)(frame + i), i == 0 ? 20000 - 9 * 12 - 1 : 11);
    const double lead = m.HardSIDLead();
    if (frame > 50 * 6) { low = std::min(low, lead); high = std::max(high, lead); }
    at += 0.020 / 0.997 + std::max(-100.0, std::min(100.0, lead * 10)) * 1e-6;
    Sleep(at - SimNow());
  }
  const HardSID_Class::Stats st = m.hardsids_[0].dev->GetStats();
  char info[128];
  std::snprintf(info, sizeof(info), "lead %.1f to %.1f ms, stretch %.4f, starts %u, underruns %u", low, high, st.stretch, st.starts, st.underruns);
  Check(low > -15 && high < 15, "buffer level follows the device clock", info);
  Check(st.starts == 1 && st.underruns == 0, "no gap with a 60 ms buffer", info);
  Sleep(0.4);
  Check(m.HardSIDLead() == 0, "no lead after playback");
}

static void Tempo(double seconds, int per_frame, double speed, int cushion, double stretch, bool want_drain)
{
  HardSID_Class hs;
  if (!hs.Open(0, Setup(HS_CLOCK_HZ, cushion, stretch))) return Check(false, "open", hs.Error());
  const size_t skip = Tune().size();
  sim.gaps.clear();
  sim.free_at = sim.starved = 0;
  Play(hs, seconds, per_frame, speed);
  const HardSID_Class::Stats st = hs.GetStats();
  SimAdvance();
  const std::string gaps = GapText();
  const bool gap = sim.starved > 0.001;
  const double starved = sim.starved;
  hs.Close();
  char info[160];
  snprintf(info, sizeof(info), "%s, empty %.1f ms, buffer %.0f of %d ms, stretch %.4f, %llu packages, %u starts, %u underruns", gaps.c_str(), starved * 1000,
           st.buffered_ms, cushion, st.stretch, (unsigned long long)st.packages, st.starts, st.underruns);
  if (want_drain) {
    Check(st.buffered_ms < cushion * 0.35, "without tempo correction the buffer drains", info);
    return;
  }
  Check(!gap && st.underruns == 0 && st.starts == 1, "no gap", info);
  Check(hs.Error().empty(), "no false stall", hs.Error());
  Check(st.buffered_ms > cushion * 0.4 && st.buffered_ms < cushion * 1.6, "buffer level holds");
  const std::vector<Played> t = Tune();
  const int count = (int)(seconds * 50) * per_frame;
  bool same = t.size() >= skip + count;
  for (int i = 0; same && i < count; i++)
    same = t[skip + i].val == (uint8_t)(i / per_frame + i % per_frame) && t[skip + i].chip == 1 + i % per_frame % 2;
  Check(same, "every write played once, in order", std::to_string(count));
  Check(sim.escapes == 0, "no FF FF sent");
}

static void TestPause(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 100));
  hs.Write(0, 0x18, 0x0F, 10);
  Sleep(0.4);
  SimAdvance();
  Check(sim.played.back().reg == 0x18 && sim.played.back().val == 0x0F, "single write plays without a following one");
  Play(hs, 0.6, 10, 1.0);
  Sleep(0.5);
  SimAdvance();
  sim.gaps.clear();
  sim.free_at = 0;
  Play(hs, 1.0, 10, 1.0);
  SimAdvance();
  Check(sim.gaps.empty() && hs.GetStats().starts == 3 && hs.GetStats().underruns == 0, "restart after a pause is clean",
        GapText() + ", starts " + std::to_string(hs.GetStats().starts));
}

static void TestReset(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 100));
  Play(hs, 0.4, 10, 1.0);
  const size_t before = SimPlayed();
  hs.Reset();
  hs.Reset();
  Check(hs.Read(1, 2) == 0, "read returns 0 after reset");
  Sleep(0.5);
  SimAdvance();
  std::vector<Played> p;
  size_t tune;
  {
    SimLock hold;
    p.assign(sim.played.begin() + before, sim.played.end());
    tune = Tune().size();
  }
  size_t zeros = 0;
  while (zeros < p.size() && p[p.size() - 1 - zeros].val == 0) zeros++;
  Check(zeros >= 100 && zeros < 110 && tune >= 200, "reset clears all chips once, behind the tune", std::to_string(zeros));
  Play(hs, 0.4, 10, 1.0, 50);
  hs.Close();
  SimAdvance();
  bool clear = sim.played.size() > 100;
  for (size_t i = 0; clear && i < 100; i++) clear = sim.played[sim.played.size() - 1 - i].val == 0;
  Check(clear, "close clears all chips");
}

static void TestStall(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 200));
  Play(hs, 1.0, 10, 1.0);
  Check(hs.IsOpen(), "plays before the stall", hs.Error());
  SimSet(sim.swallow);
  Play(hs, 2.0, 10, 1.0);
  Check(!hs.IsOpen() && hs.Error().find("skips") != std::string::npos, "stall reported", hs.Error());
}

static void TestUnplug(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 100));
  Play(hs, 0.3, 10, 1.0);
  SimSet(sim.unplugged);
  const double start = SimNow();
  Play(hs, 0.3, 10, 1.0);
  Check(!hs.IsOpen() && !hs.Write(0, 4, 1, 10) && !hs.Error().empty(), "unplug reported", hs.Error());
  hs.Close();
  Check(SimNow() - start < 1.0, "close after unplug does not hang");
}

/* A caller without own timing is held to real time */
static void TestPressure(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 100));
  const double start = SimNow();
  for (int i = 0; i < 300; i++) hs.Write(1, 2, (uint8_t)i, 10000);
  const double took = SimNow() - start;
  Check(took > 2.0 && took < 3.1, "3 s of writes block the caller", std::to_string(took));
  Check(hs.IsOpen(), "device keeps playing", hs.Error());
}

static void TestMute(void)
{
  HardSID_Class hs;
  hs.Open(0, Setup(HS_CLOCK_HZ, 50));
  auto last = [&]() {
    Sleep(0.3);
    SimAdvance();
    SimLock hold;
    int val = -1;
    for (const Played & p : sim.played) if (p.chip == 1 && p.reg == 0x18) val = p.val;
    return val;
  };
  hs.Write(1, 0x18, 0x1F, 10);
  Check(last() == 0x1F, "volume plays");
  hs.SetMuted(true);
  Check(last() == 0x10, "mute clears the volume, keeps the filter mode");
  hs.Write(1, 0x18, 0x2C, 10);
  Check(last() == 0x20 && hs.Read(1, 0x18) == 0x2C, "volume writes stay muted");
  hs.SetMuted(false);
  Check(last() == 0x2C, "unmute restores the volume");
}

static void TestManager(void)
{
  {
    USBSID_Manager m;
    Check(!m.OpenAll({}) && m.BoardCount() == 0 && sim.ring.empty(), "4U stays closed unless asked for");
    Check(!m.OpenAll({"hardsid:4x"}) && !m.OpenAll({"hardsid:4u:"}) && !m.OpenAll({"hardsid:4u:5"})
          && !m.OpenAll({"hardsid:4u:2,2"}) && !m.OpenAll({"hardsid:4u:2,"}) && !m.OpenAll({"hardsid:4u2"})
          && !m.OpenAll({"hardsid:"}), "wrong names refused");
    Check(m.OpenAll({"hardsid:4u"}) && m.TotalSIDs() == 4, "all four sockets");
  }
  SimReset();
  USBSID_Manager m;
  Check(m.OpenAll({"hardsid:4u:3,2"}) && m.TotalSIDs() == 2 && m.BoardCount() == 1, "two sockets give two SIDs");
  Check(m.Boards()[0].serial == "hardsid:4u:3,2" && m.Boards()[0].numsids == 2 && m.LogicalMap()[1].local_slot == 1
        && m.Board(0) == nullptr && m.FirmwareVersionInt(0) == -1 && !m.RefreshBoardInfo(0), "board info");
  m.SetClockRateAll(1000000, false);
  const size_t before = SimPlayed();
  m.WriteRingCycled(0, 0x04, 0x11, 99);
  m.WriteRingCycled(1, 0x24, 0x21, 999);
  const uint8_t items[] = {0x06, 0xF0, 0x01, 0xF3, 0x26, 0xA0, 0x01, 0xF3, 0x45, 0x55, 0x00, 0x63, 0x07, 0x66, 0x00, 0x63};
  m.WriteRingCycledN(0, items, 4);
  Check(m.Read(1, 0x24) == 0x21 && m.Read(0, 0x06) == 0xF0, "read returns the last write");
  const uint8_t regs[2] = {0x04, 0x26};
  uint8_t out[2] = {0, 0};
  Check(m.ReadMulti(0, regs, out, 2) == 2 && out[0] == 0x11 && out[1] == 0xA0 && m.RingFreeBytes(1) > 0, "read several, ring has room");
  Sleep(0.6);
  SimAdvance();
  std::vector<Played> p;
  {
    SimLock hold;
    p.assign(sim.played.begin() + before, sim.played.end());
  }
  Check(p.size() == 5 && p[0].chip == 2 && p[0].reg == 4 && p[0].val == 0x11 && p[1].chip == 1 && p[1].reg == 4 && p[1].val == 0x21
        && p[2].chip == 2 && p[3].chip == 1 && p[4].chip == 2 && p[4].reg == 7, "registers reach their sockets, unknown SID dropped",
        std::to_string(p.size()));
  const double us = p.size() == 5 ? (p[4].at - p[0].at) * 1e6 : 0;
  Check(us > 2190 && us < 2210, "cycles play one longer than sent, as on a USBSID-Pico", std::to_string(us));
  Check(!m.AnyBoardLost() && !m.BoardLost(0) && !m.BoardLost(5), "board present");
  SimSet(sim.unplugged);
  Sleep(0.1);
  m.WriteRingCycled(0, 0x04, 0x11, 99);
  Sleep(0.4);
  Check(m.AnyBoardLost() && m.BoardLost(0) && m.RingFreeBytes(0) > 0, "unplug reported, callers do not wait");
  m.CloseAll();
  SimReset();

  /* A USBSID-Pico comes first */
  Check(m.OpenAll({"hardsid:4u:2"}), "open again");
  m.devices_.push_back(std::unique_ptr<USBSID_NS::USBSID_Class>(new USBSID_NS::USBSID_Class()));
  USBSID_Manager::BoardInfo pico;
  pico.numsids = 2;
  m.boards_.insert(m.boards_.begin(), pico);
  m.BuildLogicalMap();
  Check(m.TotalSIDs() == 3 && m.HardSIDOf(1) == nullptr && m.HardSIDOf(2) == &m.hardsids_[0] && m.Board(0) != nullptr
        && m.Board(1) == nullptr && !m.BoardLost(1), "4U numbered after a USBSID-Pico");
  m.WriteRingCycled(2, 0x04, 0x77, 10);
  Check(m.Read(2, 0x04) == 0x77, "third SID is the 4U");
}

static void TestUplay(void)
{
#ifdef __APPLE__
  /* CI runs a macOS older than 27.3.1 */
  if (std::getenv("CI")) {
    sim.libusb_micro = 28;
    HardSID_Class dev;
    const bool refused = !dev.Open() && sim.closed == 0;
    Check(refused, "4U refused with libusb 1.0.28 on an older macOS", dev.Error());
    sim.libusb_micro = 27;
  }
#endif
  sim.product = 0x8581;
  Check(HardSID_Class::Count() == 0 && HardSID_Class::Count(HS_UPLAY) == 1, "UPlay counted as its own model");
  USBSID_Manager m;
  Check(!m.OpenAll({"hardsid:4u"}) && !m.OpenAll({"hardsid:uplay:3"}) && !m.OpenAll({"hardsid:uplay:1,2"})
        && !m.OpenAll({"hardsid:uplay:"}) && sim.ring.empty(), "4U and wrong sockets refused");
  Check(m.OpenAll({"hardsid:uplay:2"}) && m.TotalSIDs() == 1 && sim.relay == 1 && sim.power, "socket 2 connected and powered");
  m.SetClockRateAll(1000000, false);
  const size_t before = SimPlayed();
  m.WriteRingCycled(0, 0x04, 0x11, 99);
  m.WriteRingCycled(0, 0x18, 0x0F, 999);
  Sleep(0.6);
  SimAdvance();
  {
    SimLock hold;
    const std::vector<Played> p(sim.played.begin() + before, sim.played.end());
    Check(p.size() == 2 && p[0].chip == 1 && p[0].reg == 4 && p[0].val == 0x11 && p[1].reg == 0x18
          && p[1].at - p[0].at > 0.00099 && p[1].at - p[0].at < 0.00101, "writes play on socket 2, on time");
  }
  m.CloseAll();
  SimAdvance();
  Check(!sim.power && sim.played.back().val == 0 && sim.escapes == 0, "close clears and powers the SID down");
  Check(m.OpenAll({"hardsid:uplay"}) && sim.relay == 0 && sim.power, "socket 1 by default");
}

int main(int argc, char ** argv)
{
  const std::map<std::string, std::function<void()>> cases = {
    {"stream", TestStream}, {"open", TestOpen},
    {"sparse", [] { Tempo(4, 10, 1.0, 200, 0.015, false); }},
    {"slow", [] { Tempo(14, 10, 0.988, 200, 0.015, false); }},
    {"nostretch", [] { Tempo(14, 10, 0.988, 200, 0, true); }},
    {"fast", [] { Tempo(12, 10, 1.005, 200, 0.015, false); }},
    {"paced", [] { Paced(0x8580); }},
    {"paceduplay", [] { Paced(0x8581); }},
    {"dense", [] { Tempo(12, 96, 0.995, 200, 0.015, false); }},
    {"pause", TestPause}, {"reset", TestReset}, {"stall", TestStall}, {"unplug", TestUnplug},
    {"pressure", TestPressure}, {"mute", TestMute}, {"manager", TestManager}, {"uplay", TestUplay},
    {"ci", [] {
      TestStream();
      for (void (*test)(void) : {TestOpen, TestMute, TestManager, TestUplay, TestUnplug}) {
        SimReset();
        test();
      }
    }},
  };
  const auto it = cases.find(argc > 1 ? argv[1] : "");
  if (it == cases.end()) {
    for (const auto & c : cases) printf("%s\n", c.first.c_str());
    return 2;
  }
  it->second();
  return failed ? 1 : 0;
}
