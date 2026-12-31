/*
 * C++ API test for driver-repo/src, built by test/ci/build.sh.
 * Exercises USBSID.h and USBSID_Manager.h without opening a board:
 * no USBSID_Init() or OpenAll() calls.
 */

#include <cstdio>
#include <cstring>
#include <vector>

#include "USBSID.h"
#include "USBSID_Manager.h"

using namespace USBSID_NS;

static int failures = 0;

/**
 * @brief: Report a failed check.
 *
 * @param ok: check result
 * @param what: description printed on failure
 */
static void check(bool ok, const char *what)
{
  if (!ok) {
    std::printf("FAIL: %s\n", what);
    failures++;
  }
}

int main(void)
{
  {
    USBSID_Class us;
    check(us.USBSID_isInitialised(), "initialised");
    check(!us.USBSID_isOpen(), "not open");
    check(us.USBSID_GetRefreshRate() > 0, "refreshrate");
    check(us.USBSID_GetRasterRate() > 0, "rasterrate");
    check(us.USBSID_GetClockRate() == 0, "clockrate without connection");
    us.USBSID_SetTargetSerial("CI-NO-SUCH-SERIAL");
    us.USBSID_SetTargetIndex(0);
    check(us.USBSID_GetSerial().empty(), "empty serial before open");
    uint8_t cfg[SOCKET_BUFFER_SIZE] = {0};
    check(us.USBSID_GetSocketConfig(cfg) == nullptr, "socketconfig without connection");
    check(std::strcmp(USBSID_Class::USBSID_ChipTypeName(CHIP_TESID), "TESID") == 0, "chiptypename");
    check(std::strcmp(USBSID_Class::USBSID_ChipTypeName(CHIP_COUNT), "Unknown") == 0, "chiptypename out of range");
    check(std::strcmp(USBSID_Class::USBSID_ChipTypeName(1000), "Unknown") == 0, "chiptypename far out of range");
    check(std::strcmp(USBSID_Class::USBSID_SIDTypeName(2), "8580") == 0, "sidtypename");
    check(std::strcmp(USBSID_Class::USBSID_SIDTypeName(5), "Unknown") == 0, "sidtypename out of range");
#ifdef USBSID_SID_STREAM
    {
      uint8_t mem[128];
      USBSID_StreamState st;
      check(us.USBSID_StreamStart(1000, 0) == -1, "streamstart without connection");
      check(us.USBSID_StreamStop() == 0, "streamstop without stream");
      check(!us.USBSID_StreamRunning(), "streamrunning without stream");
      check(us.USBSID_ReadCached(0x1B) == -1, "readcached without stream");
      check(us.USBSID_GetSidMemory(mem) == 0, "getsidmemory without stream");
      check(us.USBSID_GetStreamState(0, &st) && st.frames == 0, "streamstate without stream");
    }
#endif /* USBSID_SID_STREAM */
    check(us.USBSID_WaitForCycle(1000) > 0, "waitforcycle");
    check(us.USBSID_RingFree() == 0, "ringfree without ringbuffer");
    const uint8_t items[8] = {0x18, 0x0F, 0x00, 0x08, 0x18, 0x00, 0x00, 0x08};
    us.USBSID_WriteRingCycledN(items, 2);
    us.USBSID_SetMuted(true);
    us.USBSID_SetMuted(false);
    us.USBSID_SetPassive(true);
    check(us.USBSID_SendCommand(items, 4) == -1, "sendcommand without connection");
    uint8_t reply[5] = {0};
    check(us.USBSID_ReadResponse(reply, 1) == -1, "readresponse without connection");
    check(us.USBSID_SendConfig(US_FEATURES, 0, 0, 0, 0) == -1, "sendconfig without connection");
    check(us.USBSID_GetFeatures() == -1, "getfeatures without connection");
    check(us.USBSID_GetFirmwareVersionInt() == -1, "getfirmwareversionint without connection");
    USBSID_CloneCaps caps;
    check(caps.variants_fmopl == 0 && CLONE_CAPF_SKPICO_U64 == 0x80, "clone caps defaults");
    check(us.USBSID_CloneGetCaps(1, 1, &caps) == -1, "clonegetcaps without connection");
    check(us.USBSID_UploadTune(items, sizeof items, UPLOAD_FILE_SID) == -1, "uploadtune without connection");
    check(us.USBSID_UploadTune(nullptr, 4, UPLOAD_FILE_SID) == -1, "uploadtune NULL data");
    check(us.USBSID_PlayerSetPlaytime(1000) == -1, "playersetplaytime without connection");
    check(us.USBSID_PlayerLoad(0) == -1, "playerload without connection");
    check(us.USBSID_PlayerCommand(SID_PLAYER_STOP) == -1, "playercommand without connection");
    check(us.USBSID_PlayerMute(0, 0, true) == -1, "playermute without connection");
    check(us.USBSID_PlayerTime() == -1, "playertime without connection");
    check(!us.USBSID_PlayerMuted(reply), "playermuted without connection");
    check(us.USBSID_Close() == 0, "close unopened");
  }

  std::vector<USBSID_DeviceInfo> found = USBSID_EnumerateDevices();
  check(USBSID_Manager::Enumerate().size() == found.size(), "enumerate");

  {
    USBSID_Manager mgr;
    check(mgr.TotalSIDs() == 0, "mgr totalsids");
    check(mgr.BoardCount() == 0, "mgr boardcount");
    check(mgr.Boards().empty(), "mgr boards");
    check(mgr.FirmwareVersionInt(0) == -1 && mgr.FirmwareVersionInt(-1) == -1, "mgr fwversionint no board");
    check(mgr.LogicalMap().empty(), "mgr logicalmap");
    check(mgr.Board(0) == nullptr, "mgr board out of range");
    check(mgr.Board(-1) == nullptr, "mgr board negative");
    mgr.WriteRing(0, 0x18, 0x0F);
    mgr.WriteRingCycled(-1, 0x18, 0x0F, 8);
    check(mgr.Read(0, 0x1B) == 0, "mgr read");
    uint8_t regs[2] = {0x1B, 0x1C}, vals[2] = {0, 0};
    check(mgr.ReadMulti(0, regs, vals, 2) == -1, "mgr readmulti unknown sid");
#ifdef USBSID_SID_STREAM
    check(mgr.StreamStartAll(0) == 0, "mgr streamstartall without boards");
    mgr.StreamStopAll();
    check(mgr.ReadCached(0, 0x1B) == -1, "mgr readcached unknown sid");
#endif /* USBSID_SID_STREAM */
    const uint8_t items[4] = {0x18, 0x0F, 0x00, 0x08};
    mgr.WriteRingCycledN(0, items, 1);
    check(mgr.RingFreeBytes(0) == 0, "mgr ringfree unknown sid");
    check(!mgr.AnyBoardLost(), "mgr anyboardlost without boards");
    check(!mgr.BoardLost(0), "mgr boardlost unknown board");
    mgr.FlushBoard(-1);
    mgr.SetMutedAll(true);
    mgr.SetMutedAll(false);
    mgr.FlushAll();
    mgr.MuteAll();
    mgr.UnMuteAll();
    mgr.CloseAll();
  }

  std::printf("cpp_api_test: %lu board(s) attached, %s\n", (unsigned long)found.size(),
              failures ? "FAILED" : "OK");
  return failures ? 1 : 0;
}
