/*
 * Test fixture for shim-test.sh: stands in for Termux's
 * libtermux-exec-ld-preload.so.  It only has to be a loadable ELF object, so a
 * child that inherits it in LD_PRELOAD starts without a loader warning.
 */

int termux_exec_stub_anchor;
