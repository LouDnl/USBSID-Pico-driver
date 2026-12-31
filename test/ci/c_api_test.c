/*
 * C API test for driver-repo/src, built as strict C by test/ci/build.sh.
 * Exercises USBSIDInterface.h and USBSIDManagerInterface.h without opening
 * a board: no init_USBSID() or openall_USBSIDMgr() calls.
 */

#include <stdio.h>
#include <string.h>

#include "USBSIDInterface.h"
#include "USBSIDManagerInterface.h"

static int failures = 0;

/**
 * @brief: Report a failed check.
 *
 * @param ok: check result
 * @param what: description printed on failure
 */
static void check(int ok, const char *what)
{
  if (!ok) {
    printf("FAIL: %s\n", what);
    failures++;
  }
}

int main(void)
{
  USBSIDitf us;
  USBSIDmgr mgr;
  USBSIDdevinfo devs[4];
  USBSIDboardinfo board;
  USBSIDlogicalslot slot;
  uint8_t cfg[USBSID_SOCKETCONFIG_LEN];
  char serial[USBSID_SERIAL_LEN];
  int found;
  const uint8_t items[4] = {0x18, 0x0F, 0x00, 0x08};

  /* NULL handle */
  check(init_USBSID(NULL, false, false) == -1, "init NULL");
  check(!initialised_USBSID(NULL), "initialised NULL");
  check(!available_USBSID(NULL), "available NULL");
  check(!portisopen_USBSID(NULL), "portisopen NULL");
  check(!devicelost_USBSID(NULL), "devicelost NULL");
  check(getrefreshrate_USBSID(NULL) == 0, "refreshrate NULL");
  check(getrasterrate_USBSID(NULL) == 0, "rasterrate NULL");
  check(getserial_USBSID(NULL, serial, sizeof serial) == -1, "getserial NULL");
  check(!getsocketconfig_USBSID(NULL, cfg), "socketconfig NULL");
  check(waitforcycle_USBSID(NULL, 10) == 0, "waitforcycle NULL");
  resetringbuffer_USBSID(NULL);
  check(ringfree_USBSID(NULL) == 0, "ringfree NULL");
  writeringcycledn_USBSID(NULL, items, 1);
  setmuted_USBSID(NULL, true);
  setpassive_USBSID(NULL, true);
  check(sendcommand_USBSID(NULL, items, 4) == -1, "sendcommand NULL");
  check(readresponse_USBSID(NULL, cfg, 1) == -1, "readresponse NULL");
  check(readmulti_USBSID(NULL, items, cfg, 1) == -1, "readmulti NULL");
  {
    USBSIDclonecaps caps;
    memset(&caps, 0, sizeof caps);
    caps.variants_fmopl = 0x01;
    check(clonecaps_USBSID(NULL, 1, 1, &caps) == -1 && caps.variants_fmopl == 0x01,
          "clonecaps NULL");
  }
#ifdef USBSID_SID_STREAM
  check(streamstart_USBSID(NULL, 0, 0) == -1, "streamstart NULL");
  check(streamstop_USBSID(NULL) == -1, "streamstop NULL");
  check(!streamrunning_USBSID(NULL), "streamrunning NULL");
  check(streamquery_USBSID(NULL, cfg) == -1, "streamquery NULL");
  check(readcached_USBSID(NULL, 0x1B) == -1, "readcached NULL");
  check(getsidmemory_USBSID(NULL, cfg) == -1, "getsidmemory NULL");
  check(!getstreamstate_USBSID(NULL, 0, NULL), "getstreamstate NULL");
  setstreamcallback_USBSID(NULL, NULL, NULL);
#endif /* USBSID_SID_STREAM */
  check(sendconfig_USBSID(NULL, 0x82, 0, 0, 0, 0) == -1, "sendconfig NULL");
  check(getfeatures_USBSID(NULL) == -1, "getfeatures NULL");
  check(getfirmwareversionint_USBSID(NULL) == -1, "getfirmwareversionint NULL");
  check(uploadtune_USBSID(NULL, items, 4, USBSID_UPLOAD_FILE_SID) == -1, "uploadtune NULL");
  check(playersetplaytime_USBSID(NULL, 1000) == -1, "playersetplaytime NULL");
  check(playerload_USBSID(NULL, 0) == -1, "playerload NULL");
  check(playercommand_USBSID(NULL, USBSID_PLAYER_STOP) == -1, "playercommand NULL");
  check(playermute_USBSID(NULL, 1, 1, true) == -1, "playermute NULL");
  check(playertime_USBSID(NULL) == -1, "playertime NULL");
  check(!playermuted_USBSID(NULL, cfg), "playermuted NULL");
  check(strcmp(chiptypename_USBSID(0), "MOS") == 0, "chiptypename");
  check(strcmp(chiptypename_USBSID(-1), "Unknown") == 0, "chiptypename out of range");
  check(strcmp(sidtypename_USBSID(3), "6581") == 0, "sidtypename");
  check(strcmp(sidtypename_USBSID(-1), "Unknown") == 0, "sidtypename out of range");
  close_USBSID(NULL);

  /* Unopened handle */
  us = create_USBSID();
  check(us != NULL, "create");
  check(initialised_USBSID(us), "initialised");
  check(!portisopen_USBSID(us), "not open");
  check(!devicelost_USBSID(us), "not lost without connection");
  check(getrefreshrate_USBSID(us) > 0, "refreshrate");
  check(getrasterrate_USBSID(us) > 0, "rasterrate");
  check(getclockrate_USBSID(us) == 0, "clockrate without connection");
  settargetserial_USBSID(us, "CI-NO-SUCH-SERIAL");
  settargetserial_USBSID(us, NULL);
  settargetindex_USBSID(us, 0);
  memset(serial, 'x', sizeof serial);
  check(getserial_USBSID(us, serial, sizeof serial) == 0 && serial[0] == '\0',
        "empty serial before open");
  check(getserial_USBSID(us, serial, 0) == -1, "getserial zero length");
  check(!getsocketconfig_USBSID(us, cfg), "socketconfig without connection");
  check(getsocketnumsids_USBSID(us, 1, NULL) == 0, "socketnumsids NULL cfg");
  check(waitforcycle_USBSID(us, 1000) > 0, "waitforcycle");
  check(ringfree_USBSID(us) == 0, "ringfree without ringbuffer");
  writeringcycledn_USBSID(us, items, 1);
  writeringcycledn_USBSID(us, NULL, 1);
  setmuted_USBSID(us, true);
  setmuted_USBSID(us, false);
  setpassive_USBSID(us, true);
  check(sendcommand_USBSID(us, items, 4) == -1, "sendcommand without connection");
  check(readresponse_USBSID(us, cfg, 1) == -1, "readresponse without connection");
  check(readmulti_USBSID(us, items, cfg, 1) == -1, "readmulti without connection");
  {
    USBSIDclonecaps caps;
    check(clonecaps_USBSID(us, 1, 1, &caps) == -1, "clonecaps without connection");
  }
#ifdef USBSID_SID_STREAM
  {
    uint8_t mem[128];
    USBSIDstreamstate st;
    check(streamstart_USBSID(us, 1000, 0) == -1, "streamstart without connection");
    check(streamstop_USBSID(us) == 0, "streamstop without stream");
    check(!streamrunning_USBSID(us), "streamrunning without stream");
    check(streamquery_USBSID(us, mem) == -1, "streamquery without connection");
    check(readcached_USBSID(us, 0x1B) == -1, "readcached without stream");
    check(getsidmemory_USBSID(us, mem) == 0, "getsidmemory without stream");
    check(getstreamstate_USBSID(us, 0, &st) && st.frames == 0, "getstreamstate without stream");
    check(!getstreamstate_USBSID(us, 4, &st), "getstreamstate invalid sid");
    setstreamcallback_USBSID(us, NULL, NULL);
  }
#endif /* USBSID_SID_STREAM */
  check(getfeatures_USBSID(us) == -1, "getfeatures without connection");
  check(getfirmwareversionint_USBSID(us) == -1, "getfirmwareversionint without connection");
  check(uploadtune_USBSID(us, items, 4, USBSID_UPLOAD_FILE_PRG) == -1, "uploadtune without connection");
  check(playercommand_USBSID(us, USBSID_PLAYER_PAUSE) == -1, "playercommand without connection");
  check(playertime_USBSID(us) == -1, "playertime without connection");
  check(!playermuted_USBSID(us, NULL), "playermuted NULL state");
  check(!playermuted_USBSID(us, cfg), "playermuted without connection");
  close_USBSID(us);

  /* Enumeration opens nothing for I/O, zero boards on CI */
  found = enumerate_USBSID(NULL, 0);
  check(found >= 0, "enumerate count");
  check(enumerate_USBSID(NULL, 1) == -1, "enumerate NULL out");
  check(enumerate_USBSID(devs, 4) == found, "enumerate fill");

  /* Manager without boards */
  check(!openall_USBSIDMgr(NULL, NULL, 0, false, false), "openall NULL");
  check(totalsids_USBSIDMgr(NULL) == 0, "totalsids NULL");
  close_USBSIDMgr(NULL);
  check(ringfreebytes_USBSIDMgr(NULL, 0) == 0, "ringfreebytes NULL");
  check(!anyboardlost_USBSIDMgr(NULL), "anyboardlost NULL");
  check(!boardlost_USBSIDMgr(NULL, 0), "boardlost NULL");
  writeringcycledn_USBSIDMgr(NULL, 0, items, 1);
  flushboard_USBSIDMgr(NULL, 0);
  setmutedall_USBSIDMgr(NULL, true);
  mgr = create_USBSIDMgr();
  check(mgr != NULL, "mgr create");
  check(!openall_USBSIDMgr(mgr, NULL, 1, false, false), "openall NULL serials");
  check(totalsids_USBSIDMgr(mgr) == 0, "mgr totalsids");
  check(boardcount_USBSIDMgr(mgr) == 0, "mgr boardcount");
  check(!getboardinfo_USBSIDMgr(mgr, 0, &board), "mgr boardinfo");
  check(getfirmwareversionint_USBSIDMgr(mgr, 0) == -1, "mgr firmwareversionint out of range");
  check(!getlogicalslot_USBSIDMgr(mgr, 0, &slot), "mgr logicalslot");
  check(getslotsocket_USBSIDMgr(mgr, 0) == -1, "mgr slotsocket");
  check(board_USBSIDMgr(NULL, 0) == NULL, "mgr board NULL");
  check(board_USBSIDMgr(mgr, 0) == NULL, "mgr board out of range");
  check(board_USBSIDMgr(mgr, -1) == NULL, "mgr board negative");
  writering_USBSIDMgr(mgr, 0, 0x18, 0x0F);
  writeringcycled_USBSIDMgr(mgr, -1, 0x18, 0x0F, 8);
  check(read_USBSIDMgr(mgr, 0, 0x1B) == 0, "mgr read");
  check(readmulti_USBSIDMgr(mgr, 0, items, cfg, 1) == -1, "mgr readmulti unknown sid");
  check(readmulti_USBSIDMgr(NULL, 0, items, cfg, 1) == -1, "mgr readmulti NULL");
#ifdef USBSID_SID_STREAM
  check(streamstartall_USBSIDMgr(mgr, 0) == 0, "mgr streamstartall without boards");
  streamstopall_USBSIDMgr(mgr);
  check(readcached_USBSIDMgr(mgr, 0, 0x1B) == -1, "mgr readcached unknown sid");
  check(readcached_USBSIDMgr(NULL, 0, 0x1B) == -1, "mgr readcached NULL");
#endif /* USBSID_SID_STREAM */
  writeringcycledn_USBSIDMgr(mgr, 0, items, 1);
  check(ringfreebytes_USBSIDMgr(mgr, 0) == 0, "mgr ringfreebytes unknown sid");
  check(!anyboardlost_USBSIDMgr(mgr), "mgr anyboardlost without boards");
  check(!boardlost_USBSIDMgr(mgr, 0), "mgr boardlost unknown board");
  flushboard_USBSIDMgr(mgr, -1);
  setmutedall_USBSIDMgr(mgr, true);
  setmutedall_USBSIDMgr(mgr, false);
  flushall_USBSIDMgr(mgr);
  muteall_USBSIDMgr(mgr);
  unmuteall_USBSIDMgr(mgr);
  closeall_USBSIDMgr(mgr);
  close_USBSIDMgr(mgr);

  printf("c_api_test: %d board(s) attached, %s\n", found,
         failures ? "FAILED" : "OK");
  return failures ? 1 : 0;
}
