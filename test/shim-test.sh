#!/usr/bin/env bash
#
# Behavioural tests for shim/freebuff-spawn-shim.c, runnable on any Linux/macOS
# bash with a C compiler.
#
# The fixtures are two tiny programs: a launcher that starts a child the way
# freebuff starts its broker (execve, plus posix_spawn for the defensive hook),
# and a fake loader that prints the argv and LD_PRELOAD it was handed.  The same
# program is linked with a `linker64` interpreter to stand in for a bionic
# Termux child, and a stub shared object stands in for termux-exec's preload.
# The shim is compiled for the host, preloaded into the launcher, and observed
# from outside, so nothing here needs Termux or the 136 MB binary.
#
# Usage: bash test/shim-test.sh        (CC=clang to pick the compiler)

set -uo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d 2>/dev/null || mktemp -d -t freebuff-shim-test)
trap 'chmod -R u+w "$WORK" 2>/dev/null; rm -rf "$WORK"' EXIT

PASS=0
FAIL=0

# shellcheck source=/dev/null
source "$HERE/test/assertions.sh"

# ------------------------------------------------------------------ fixtures --

CC=${CC:-cc}
if ! command -v "$CC" >/dev/null 2>&1; then
    printf 'SKIP: no C compiler (%s) on PATH; set CC to one\n' "$CC"
    exit 0
fi

build() { # out source [flags...]
    local out=$1 src=$2
    shift 2
    "$CC" "$@" -o "$out" "$src" 2>"$WORK/build.log"
}

if ! build "$WORK/shim.so" "$HERE/shim/freebuff-spawn-shim.c" \
        -fPIC -shared -nostdlib -nostdinc -O2 -Wall -Wextra -Werror; then
    printf 'SKIP: the shim does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi
if ! build "$WORK/launcher" "$HERE/test/shim/launcher.c" -O2; then
    printf 'SKIP: the launcher fixture does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi
if ! build "$WORK/ld.so" "$HERE/test/shim/fake-loader.c" -O2; then
    printf 'SKIP: the loader fixture does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi
if ! build "$WORK/sigsys-probe" "$HERE/test/shim/sigsys-probe.c" -O2; then
    printf 'SKIP: the seccomp probe does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi

LIBDIR=$WORK/lib
mkdir -p "$LIBDIR"
: >"$WORK/freebuff"

SHIM=$WORK/shim.so
LOADER=$WORK/ld.so
LOG=$WORK/shim.log

# Termux's preload, at the path the shim looks for under PREFIX.
TERMUX=$WORK/termux
mkdir -p "$TERMUX/lib"
if ! build "$TERMUX/lib/libtermux-exec-ld-preload.so" \
        "$HERE/test/shim/termux-exec-stub.c" -fPIC -shared -O2; then
    printf 'SKIP: the termux-exec stub does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi

# A child the shim has to treat as bionic: its PT_INTERP is named `linker64`,
# which no host can run, so this fixture only proves the classification.  The
# runnable, environment-visible case is the script child further down.  PT_INTERP
# is a GNU-ld feature; elsewhere those cases skip.
BIONIC=1
if ! build "$WORK/bionic-child" "$HERE/test/shim/fake-loader.c" -O2 \
        -Wl,--dynamic-linker="$WORK/bionic/linker64"; then
    BIONIC=0
fi

# The variables below are read by the shim inside the child.  Set them in the
# environment of the launcher directly (not through env(1)): env is itself a
# process, so the launcher would start without the shim and the run would
# silently test nothing.
run_launcher() { # args...
    PREFIX=${PREFIX_OVERRIDE:-$TERMUX} \
    LD_PRELOAD=${PRELOAD_OVERRIDE:-$SHIM} \
    PATH=${PATH_OVERRIDE:-$PATH} \
    FREEBUFF_NATIVE_LOADER="$LOADER" \
    FREEBUFF_NATIVE_LIBDIR="$LIBDIR" \
    FREEBUFF_NATIVE_BINARY="$WORK/freebuff" \
    FREEBUFF_SHIM_LOG="$LOG" \
        "$WORK/launcher" "$@" 2>&1
}

# --------------------------------------------------------------------- tests --

begin 'the broker exec is rewritten through the loader'
out=$(run_launcher "$LOADER" --terminal-command-broker)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" "argv[0]=$LOADER" 'argv[0] stays the loader'
expect_contains "$out" 'argv[1]=--library-path' 'the library path is inserted'
expect_contains "$out" "argv[2]=$LIBDIR" 'the libdir is what the wrapper exported'
expect_contains "$out" "argv[3]=$WORK/freebuff" 'the pristine binary is re-executed'
expect_contains "$out" 'argv[4]=--terminal-command-broker' 'the broker flag is preserved'
count=$(printf '%s\n' "$out" | grep -c '^argv\[')
if [[ $count == 5 ]]; then
    ok 'no extra arguments were invented'
else
    notok 'no extra arguments were invented' "wanted 5 argv lines, got $count"
fi

begin 'a glibc broker keeps the shim, so it repairs its own children'
expect_contains "$out" "LD_PRELOAD=$SHIM" 'the broker is glibc and loads the shim fine'
expect_missing "$out" 'libtermux-exec-ld-preload.so' 'no bionic preload is smuggled in'

begin 'only the broker exec is rewritten'
out=$(run_launcher "$LOADER" --version)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" 'argv[1]=--version' 'the original argument survives'
expect_missing "$out" '--library-path' 'a normal exec is left alone'
expect_contains "$out" "LD_PRELOAD=$SHIM" 'a glibc child keeps the shim'

begin 'posix_spawn is handled the same way'
out=$(run_launcher --spawn "$LOADER" --terminal-command-broker)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" 'argv[1]=--library-path' 'the spawned broker gets the loader arguments'
expect_contains "$out" "argv[3]=$WORK/freebuff" 'the spawned broker gets the binary'
expect_contains "$out" "LD_PRELOAD=$SHIM" 'the spawned broker keeps the shim too'

begin 'a script child inherits the termux-exec preload'
printf '#!/bin/sh\nprintf "LD_PRELOAD=%%s\\n" "${LD_PRELOAD:-<unset>}"\n' \
    >"$WORK/script-child"
chmod +x "$WORK/script-child"
out=$(run_launcher "$WORK/script-child" --probe)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" "LD_PRELOAD=$TERMUX/lib/libtermux-exec-ld-preload.so" \
    "the interpreter the kernel runs is Termux's"
expect_missing "$out" "$SHIM" 'the glibc shim stays out of a bionic child'

begin 'posix_spawn classifies its child the same way'
out=$(run_launcher --spawn "$WORK/script-child" --probe)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" "LD_PRELOAD=$TERMUX/lib/libtermux-exec-ld-preload.so" \
    'the spawned child gets the termux-exec preload'
expect_missing "$out" "$SHIM" 'the shim is not passed to the spawned child'

begin 'posix_spawnp resolves a bare name before classifying it'
# The fake loader is glibc, so a PATH lookup has to find it and keep the shim;
# classifying the bare name instead would make it a bionic child.
out=$(PATH_OVERRIDE="$WORK:$PATH" run_launcher --spawnp ld.so --version)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" 'argv[1]=--version' 'the program found on PATH ran'
expect_contains "$out" "LD_PRELOAD=$SHIM" 'a glibc program found on PATH keeps the shim'

# Anything the shim cannot read as ELF64 must fall back to bionic (the safe
# direction) and must not crash or block the exec hook.
classify_child() { # path -> the shim log of that run
    local logfile=$WORK/decision.log
    : >"$logfile"
    PREFIX="$TERMUX" LD_PRELOAD="$SHIM" FREEBUFF_SHIM_LOG="$logfile" \
    FREEBUFF_NATIVE_LOADER="$LOADER" FREEBUFF_NATIVE_LIBDIR="$LIBDIR" \
    FREEBUFF_NATIVE_BINARY="$WORK/freebuff" \
        timeout 10 "$WORK/launcher" "$1" --probe >/dev/null 2>&1
    cat "$logfile" 2>/dev/null || true
}

printf 'not an ELF file\n' >"$WORK/garbage"
chmod +x "$WORK/garbage"
mkdir -p "$WORK/adir"
head -c 40 "$LOADER" >"$WORK/truncated"
chmod +x "$WORK/truncated"
# A 64-byte header with ELFCLASS32 in e_ident[EI_CLASS].
printf '\177ELF\001\001\001' >"$WORK/elf32"
head -c 64 /dev/zero >>"$WORK/elf32"
mkfifo "$WORK/fifo"

begin 'a file that is not ELF is a bionic child'
expect_contains "$(classify_child "$WORK/garbage")" \
    'bionic child gets the termux-exec preload' 'garbage is not mistaken for glibc'

begin 'a truncated ELF header is a bionic child'
expect_contains "$(classify_child "$WORK/truncated")" \
    'bionic child gets the termux-exec preload' 'a short read falls back to bionic'

begin 'an ELFCLASS32 header is a bionic child'
expect_contains "$(classify_child "$WORK/elf32")" \
    'bionic child gets the termux-exec preload' 'a 32-bit ELF is not parsed as 64-bit'

begin 'a directory is a bionic child'
expect_contains "$(classify_child "$WORK/adir")" \
    'bionic child gets the termux-exec preload' 'a directory is read as unreadable'

begin 'a FIFO does not block the exec hook'
pipe_log=$(classify_child "$WORK/fifo")
expect_contains "$pipe_log" 'bionic child gets the termux-exec preload' \
    'O_NONBLOCK keeps a FIFO from hanging the agent'

begin 'a bionic child gets only the termux-exec preload'
# The shim owns the whole variable for a bionic child: an entry meant for the
# parent would be a bionic object the child never asked for.  The second entry
# is a real loadable object so the parent's loader does not warn about it.
if ! build "$WORK/libother.so" "$HERE/test/shim/termux-exec-stub.c" -fPIC -shared -O2; then
    printf 'SKIP: the extra preload fixture does not build with %s\n' "$CC"
    cat "$WORK/build.log"
    exit 0
fi
out=$(PRELOAD_OVERRIDE="$WORK/libother.so:$SHIM" run_launcher "$WORK/script-child" --probe)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" "LD_PRELOAD=$TERMUX/lib/libtermux-exec-ld-preload.so" \
    'the preload is replaced, not extended'
expect_missing "$out" "$WORK/libother.so" "the parent's extra entry is dropped"

begin 'a glibc child keeps the LD_PRELOAD it was given'
out=$(PRELOAD_OVERRIDE="$WORK/libother.so:$SHIM" run_launcher "$LOADER" --version)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" "LD_PRELOAD=$WORK/libother.so:$SHIM" \
    "a glibc child's environment is untouched"

begin 'a bionic ELF child is classified from its PT_INTERP'
if ((!BIONIC)); then
    printf 'SKIP: no PT_INTERP support from %s\n' "$CC"
else
    # The host cannot run a bionic binary, so the environment it would receive
    # is not observable; the shim logs the choice before the exec.
    decision=$WORK/bionic.log
    PREFIX="$TERMUX" LD_PRELOAD="$SHIM" FREEBUFF_SHIM_LOG="$decision" \
        "$WORK/launcher" "$WORK/bionic-child" --probe >/dev/null 2>&1
    expect_contains "$(cat "$decision" 2>/dev/null || true)" \
        'bionic child gets the termux-exec preload' \
        'the preload is chosen, not the shim'
fi

begin 'without termux-exec nothing unloadable is handed over'
out=$(PREFIX_OVERRIDE=$WORK/no-termux run_launcher "$WORK/script-child" --probe)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" 'LD_PRELOAD=<unset>' 'LD_PRELOAD is dropped instead'

begin 'a broker exec without configuration is left alone'
out=$(LD_PRELOAD="$SHIM" FREEBUFF_SHIM_LOG="$LOG" \
        "$WORK/launcher" "$LOADER" --terminal-command-broker 2>&1)
expect_status 0 $? 'launcher exits 0'
expect_contains "$out" 'argv[1]=--terminal-command-broker' 'the broken exec is not made worse'
expect_missing "$out" '--library-path' 'nothing is inserted without FREEBUFF_NATIVE_*'
expect_contains "$out" "LD_PRELOAD=$SHIM" 'the loader stays a glibc child'

begin 'the shim explains what it did'
log=$(cat "$LOG" 2>/dev/null || true)
expect_contains "$log" 'rewrote broker exec through the loader' 'the rewrite is logged'
expect_contains "$log" 'rewrote broker posix_spawn' 'the posix_spawn rewrite is logged'
expect_contains "$log" 'broker exec left broken: missing config' 'the unconfigured case is logged'
expect_contains "$log" 'bionic child gets the termux-exec preload' \
    'the environment decision is logged'

begin 'the exec trace confirms interposition'
tracelog=$WORK/trace.log
LD_PRELOAD="$SHIM" FREEBUFF_SHIM_LOG="$tracelog" FREEBUFF_SHIM_TRACE=1 \
    FREEBUFF_NATIVE_LOADER="$LOADER" FREEBUFF_NATIVE_LIBDIR="$LIBDIR" \
    FREEBUFF_NATIVE_BINARY="$WORK/freebuff" \
    "$WORK/launcher" "$LOADER" --terminal-command-broker >/dev/null 2>&1
expect_contains "$(cat "$tracelog" 2>/dev/null || true)" "[exec] $LOADER" \
    'the trace lists every exec path'
expect_contains "$(cat "$tracelog" 2>/dev/null || true)" 'rewrote broker' \
    'the trace run still logs the broker decision'

begin 'seccomp SIGSYS traps are returned as ENOSYS'
out=$(LD_PRELOAD="$SHIM" "$WORK/sigsys-probe" 2>&1)
status=$?
if [[ $status == 77 ]]; then
    printf 'SKIP: %s\n' "$out"
else
    expect_status 0 "$status" 'the probe survives the traps'
    expect_contains "$out" 'statx=-1 errno=38' 'statx falls back with ENOSYS'
    expect_contains "$out" 'pidfd_open=-1 errno=38' 'pidfd_open falls back with ENOSYS'
fi

begin 'a SIGSYS handler installed by the program is kept seccomp-safe'
out=$(LD_PRELOAD="$SHIM" "$WORK/sigsys-probe" --override 2>&1)
status=$?
if [[ $status == 77 ]]; then
    printf 'SKIP: %s\n' "$out"
else
    expect_status 0 "$status" 'the override probe survives both traps'
    expect_contains "$out" 'statx=-1 errno=38' 'the reinstalled handler still returns ENOSYS'
    expect_contains "$out" 'pidfd_open=-1 errno=38' 'the second trap is not fatal'
fi

begin 'x86_64 legacy path calls are translated to *at syscalls'
out=$(LD_PRELOAD="$SHIM" "$WORK/sigsys-probe" --legacy 2>&1)
status=$?
if [[ $status == 77 ]]; then
    printf 'SKIP: %s\n' "$out"
else
    expect_status 0 "$status" 'the legacy probe survives the traps'
    expect_contains "$out" 'access=0 errno=0' 'access is translated to faccessat'
    expect_contains "$out" 'stat=0 errno=0' 'stat is translated to newfstatat'
    expect_contains "$out" 'mkdir=0 errno=0' 'mkdir is translated to mkdirat'
fi

# ------------------------------------------------------------------- result --

printf '\n%d passed, %d failed\n' "$PASS" "$FAIL"
[[ $FAIL -eq 0 ]]
