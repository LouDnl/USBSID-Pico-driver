/* Simulated HardSID 4U or UPlay behind the libusb functions used by HardSID.cpp */
#ifndef _FAKE_LIBUSB_H_
#define _FAKE_LIBUSB_H_

#include <array>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <vector>

struct Played { double at; int chip, reg, val; };

struct Sim {
  /* Setup */
  bool present = true;
  bool busy = false;
  bool swallow = false;       /* Stopped device: takes packages, skips delays */
  bool unplugged = false;
  int mode = 0;
  int product = 0x8580;       /* 0x8581 for a UPlay */
  int libusb_micro = 27;      /* 28 or later: driver refuses a 4U on macOS before 27.3.1 */

  /* Result */
  int starts = 0;
  int relay = -1;             /* UPlay: connected socket, played writes carry it as chip */
  bool power = false;         /* UPlay: SID runs */
  int escapes = 0;            /* FF FF outside a start block */
  int released = 0, closed = 0;
  std::vector<Played> played;
  std::vector<double> gaps;   /* Seconds the device ran empty between two packages */

  double starved = 0;         /* Sum of all gaps, short ones included */

  /* State */
  struct Block { std::array<uint8_t, 512> data; double arrival; };
  std::deque<Block> ring;
  double free_at = 0;
  int play = 0, fill = 0;
};

extern Sim sim;

double SimNow(void);
void SimReset(void);
/* Hold the simulated device while a driver thread runs */
struct SimLock { SimLock(); ~SimLock(); };
void SimSet(bool & flag);
size_t SimPlayed(void);
/* Play what is due */
void SimAdvance(void);

#endif /* _FAKE_LIBUSB_H_ */
