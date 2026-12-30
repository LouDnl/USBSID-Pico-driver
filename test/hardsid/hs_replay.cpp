/* Play a recorded USBSID write list on a real HardSID 4U through USBSID_Manager
 * Usage: hs_replay <file> [device], default device hardsid:4u:2,3
 * Line format: <seconds> <sid 0-1> <register> <value> <cycles>, in decimal */
#include "USBSID_Manager.h"

#include <chrono>
#include <csignal>
#include <cstdio>
#include <thread>
#include <vector>

struct Line { double at; int sid, reg, val, cycles; };

static volatile std::sig_atomic_t quit = 0;
static void OnSignal(int) { quit = 1; }

int main(int argc, char ** argv)
{
  FILE * f = argc > 1 ? std::fopen(argv[1], "r") : nullptr;
  if (!f) {
    std::fprintf(stderr, "usage: hs_replay <file> [device]\n");
    return 2;
  }
  std::vector<Line> lines;
  Line l;
  while (std::fscanf(f, "%lf %d %d %d %d", &l.at, &l.sid, &l.reg, &l.val, &l.cycles) == 5) lines.push_back(l);
  std::fclose(f);

  std::signal(SIGINT, OnSignal);
  USBSID_Manager manager;
  if (!manager.OpenAll({argc > 2 ? argv[2] : "hardsid:4u:2,3"})) return 1;
  const int sids = manager.TotalSIDs();
  std::printf("%zu writes, %s, %d SIDs\n", lines.size(), manager.Boards()[0].serial.c_str(), sids);
  const auto start = std::chrono::steady_clock::now();
  for (const Line & line : lines) {
    if (quit) break;
    std::this_thread::sleep_until(start + std::chrono::duration_cast<std::chrono::steady_clock::duration>(
      std::chrono::duration<double>(line.at)));
    if (manager.AnyBoardLost()) break;
    const uint8_t reg = (uint8_t)(line.sid % sids * 0x20 + line.reg);
    manager.WriteRingCycled(line.sid % sids, reg, (uint8_t)line.val, (uint16_t)line.cycles);
  }
  const bool lost = manager.AnyBoardLost();
  manager.CloseAll();
  std::puts(lost ? "device lost" : "done");
  return lost ? 1 : 0;
}
