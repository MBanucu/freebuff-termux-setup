# shellcheck shell=bash

# The Android clipboard bridge: xclip and wl-paste shims for freebuff.
#
# freebuff's Linux clipboard code only knows xclip, xsel and wl-paste.  Termux
# has none of them, and a child process cannot read Android's clipboard at all.
# The shims ask the setup app (io.github.mbanucu.freebuffnative) to read the
# current clip, then answer freebuff exactly as the desktop tools would.  The
# call chain is:
#
#   freebuff -> xclip/wl-paste shim -> termux-open -> ClipboardRelayActivity
#
# The activity is exported, but it only reads the clipboard for a caller it can
# authenticate: the launching uid when Android records one, or a fresh one-shot
# request file carrying this script's random token.  The clip is exchanged
# through the app's external media directory because that is the only place
# both apps can reach; the shim deletes it as soon as it has copied it into
# Termux's private tmp.

# CLIPBOARD_BIN is resolved by init_paths in the entry point.  Do not touch
# $PREFIX here: this file is sourced before the environment guard has run, and
# an unset PREFIX must produce the installer's own error, not an unbound-variable
# crash.

render_clipboard_shim() {
    printf '#!%s/bin/bash\n' "$PREFIX"
    cat <<'EOF'
# managed by freebuff-native-termux.sh
#
# xclip / wl-paste for Termux.  This script is installed twice: once as xclip
# and once as wl-paste.  It is not a general clipboard implementation, only the
# small subset freebuff's paste path uses.
set -u

APP_ID=io.github.mbanucu.freebuffnative
DATA=/sdcard/Android/media/$APP_ID/freebuff-clipboard
PREFIX=${PREFIX:-/data/data/com.termux/files/usr}
CACHE=${TMPDIR:-$PREFIX/tmp}/freebuff-clipboard

# Do not pay the relay timeout on every paste when the companion app is gone.
# pm is a platform command, not a Termux package; it is fast enough to call.
if [[ -x /system/bin/pm ]]; then
    if packages=$(PATH=/system/bin:$PATH /system/bin/pm list packages "$APP_ID" 2>/dev/null); then
        grep -qx "package:$APP_ID" <<<"$packages" || exit 1
    fi
fi

# The relay is reached through termux-tools' termux-open, which broadcasts to a
# non-exported receiver in the Termux app.  Without it the shim can do nothing.
command -v termux-open >/dev/null 2>&1 || exit 1

mkdir -p "$CACHE" 2>/dev/null || exit 1
chmod 700 "$CACHE" 2>/dev/null

now_ms() { date +%s%3N 2>/dev/null || printf '%s000' "$(date +%s)"; }

NAME=${0##*/}
kind=text

case $NAME in
    xclip)
        output=0
        target=
        while (($#)); do
            case $1 in
                -o|-out) output=1 ;;
                -selection|-sel) shift ;;
                -t|-target) shift; target=${1:-} ;;
            esac
            shift
        done
        if ((!output)); then
            # Copy mode.  The relay is read-only; consume the input and fail
            # quickly so freebuff falls back to its OSC 52 path.
            cat >/dev/null 2>&1
            exit 1
        fi
        case $target in
            TARGETS) kind=types ;;
            image/png|image/jpeg|image/tiff) kind=image ;;
            text/uri-list) kind=uri ;;
            ''|text/plain|UTF8_STRING|STRING) kind=text ;;
            *) exit 1 ;;
        esac
        ;;
    wl-paste)
        while (($#)); do
            case $1 in
                --list-types) kind=types ;;
                --type)
                    shift
                    case ${1:-} in
                        image/*) kind=image ;;
                        text/uri-list) kind=uri ;;
                        ''|text/plain) kind=text ;;
                        *) exit 1 ;;
                    esac
                    ;;
            esac
            shift
        done
        ;;
    *) exit 1 ;;
esac

cache_fresh() {
    [[ -f $CACHE/ready ]] || return 1
    local stamp
    stamp=$(cat "$CACHE/ready" 2>/dev/null) || return 1
    [[ $stamp =~ ^[0-9]+$ ]] || return 1
    # freebuff asks for the URI list, the text, TARGETS and the image in one
    # burst.  Reuse one relay result for the whole burst, but not for a second
    # paste a few seconds later.
    (( $(date +%s) - stamp <= 3 ))
}

make_token() {
    local token
    token=$(od -An -N16 -tx1 /dev/urandom 2>/dev/null | tr -d ' \n')
    [[ -n $token ]] || token=$(printf '%016x%08x' "$$" "$RANDOM")
    printf '%s\n' "$token"
}

copy_from_data() {
    local tmp="$CACHE/.in.$$" f
    rm -rf "$tmp" 2>/dev/null
    mkdir -p "$tmp" 2>/dev/null || return 1
    cp -f "$DATA/status" "$tmp/status" 2>/dev/null || {
        rm -rf "$tmp" 2>/dev/null
        return 1
    }
    for f in clipboard.png clipboard.txt clipboard.uri; do
        [[ -f $DATA/$f ]] && cp -f "$DATA/$f" "$tmp/$f" 2>/dev/null
    done

    rm -f "$CACHE/ready" "$CACHE/status" "$CACHE/clipboard.png" \
        "$CACHE/clipboard.txt" "$CACHE/clipboard.uri" 2>/dev/null
    for f in status clipboard.png clipboard.txt clipboard.uri; do
        [[ -f $tmp/$f ]] && mv -f "$tmp/$f" "$CACHE/$f" 2>/dev/null
    done
    rm -rf "$tmp" 2>/dev/null
    printf '%s\n' "$(date +%s)" >"$CACHE/ready"

    # Do not leave the clip in shared storage any longer than necessary.
    rm -f "$DATA/status" "$DATA/clipboard.png" "$DATA/clipboard.txt" \
        "$DATA/clipboard.uri" "$DATA/request" "$DATA/request.tmp" 2>/dev/null
    rm -rf "$CACHE/lock" 2>/dev/null
}

relay() {
    local start=${1:-$(now_ms)} token deadline token_seen lock_start
    local owner=0 tries=0

    # Only one invocation in a paste burst may steal focus.  The first one
    # writes its token into the lock and opens the activity; the others read
    # that token and wait for the same status file.  freebuff's first two
    # probes have a one-second timeout, so the first process is often killed
    # before it can copy the result; the lock lets a later probe finish the job
    # without opening a second activity.
    if mkdir "$CACHE/lock" 2>/dev/null; then
        owner=1
    else
        while ((tries < 50)); do
            token=$(cat "$CACHE/lock/token" 2>/dev/null) || token=
            [[ -n $token ]] && break
            lock_start=$(cat "$CACHE/lock/start" 2>/dev/null) || lock_start=
            if [[ $lock_start =~ ^[0-9]+$ ]] && (( $(now_ms) - lock_start > 500 )); then
                break
            fi
            sleep 0.02
            tries=$((tries + 1))
        done
        if [[ -z ${token:-} ]]; then
            # The owner died between mkdir and publishing its token.  Take over;
            # mkdir is the arbiter if several waiters give up together.
            rm -rf "$CACHE/lock" 2>/dev/null
            if mkdir "$CACHE/lock" 2>/dev/null; then
                owner=1
            fi
        fi
    fi

    if ((owner)); then
        # A probe killed in the middle of copy_from_data (freebuff's one-second
        # timeout does exactly that) can leave its staging directory behind.
        # Holding the lock means no copy is in flight, so these are all stale.
        rm -rf "$CACHE"/.in.* 2>/dev/null
        token=$(make_token)
        printf '%s\n' "$token" >"$CACHE/lock/token"
        printf '%s\n' "$start" >"$CACHE/lock/start"
        # Android does not report a launched-from package for an activity
        # started by Termux's broadcast receiver, so the activity accepts a
        # one-shot request file from this app's external media directory.  The
        # small file is complete before termux-open runs; the activity deletes
        # it after checking the token and timestamp.
        if ! printf 'token=%s\ntime=%s\n' "$token" "$(now_ms)" >"$DATA/request" 2>/dev/null; then
            rm -rf "$CACHE/lock" 2>/dev/null
            return 1
        fi
        if ! termux-open "freebuff-clipboard://relay?token=$token" >/dev/null 2>&1; then
            rm -f "$DATA/request" 2>/dev/null
            rm -rf "$CACHE/lock" 2>/dev/null
            return 1
        fi
    fi

    [[ -n ${token:-} ]] || return 1

    deadline=$(( start + 4500 ))
    while (( $(now_ms) < deadline )); do
        if [[ -s $DATA/status ]]; then
            token_seen=$(sed -n 's/^token=//p' "$DATA/status" 2>/dev/null | head -n 1)
            if [[ $token_seen == "$token" ]]; then
                if copy_from_data; then
                    return 0
                fi
            fi
        fi
        sleep 0.04
    done
    rm -rf "$CACHE/lock" 2>/dev/null
    return 1
}

ensure_data() {
    cache_fresh && return 0
    rm -f "$CACHE/ready" 2>/dev/null
    relay "$1"
}

start=$(now_ms)
ensure_data "$start" || exit 1

case $kind in
    types)
        [[ $NAME == xclip ]] && printf 'TARGETS\n'
        [[ -f $CACHE/clipboard.png ]] && printf 'image/png\n'
        [[ -f $CACHE/clipboard.uri ]] && printf 'text/uri-list\n'
        [[ -f $CACHE/clipboard.txt ]] && printf 'text/plain\n'
        exit 0
        ;;
    image)
        [[ -s $CACHE/clipboard.png ]] || exit 1
        cat "$CACHE/clipboard.png"
        ;;
    uri)
        [[ -s $CACHE/clipboard.uri ]] || exit 1
        cat "$CACHE/clipboard.uri"
        ;;
    text)
        [[ -f $CACHE/clipboard.txt ]] || exit 1
        cat "$CACHE/clipboard.txt"
        ;;
    *) exit 1 ;;
esac
EOF
}

check_clipboard() {
    local want=$1 name file missing=0
    for name in xclip wl-paste; do
        file=$CLIPBOARD_BIN/$name
        if [[ ! -f $file ]]; then
            warn "missing: clipboard $name shim at $file"
            MISSING=$((MISSING + 1))
            missing=$((missing + 1))
        elif [[ $(cat "$file") != "$want" ]]; then
            warn "clipboard $name shim out of date at $file (install would update it)"
            MISSING=$((MISSING + 1))
            missing=$((missing + 1))
        elif [[ ! -x $file ]]; then
            warn "clipboard $name shim is not executable at $file"
            MISSING=$((MISSING + 1))
            missing=$((missing + 1))
        fi
    done
    ((missing)) || ok "clipboard shims up to date ($CLIPBOARD_BIN)"
}

ensure_clipboard() {
    local want name file
    want=$(render_clipboard_shim)

    if ((CHECK)); then
        check_clipboard "$want"
        return 0
    fi

    if ((!FORCE)) &&
       [[ -f $CLIPBOARD_BIN/xclip && -f $CLIPBOARD_BIN/wl-paste ]] &&
       [[ $(cat "$CLIPBOARD_BIN/xclip") == "$want" ]] &&
       [[ $(cat "$CLIPBOARD_BIN/wl-paste") == "$want" ]] &&
       [[ -x $CLIPBOARD_BIN/xclip && -x $CLIPBOARD_BIN/wl-paste ]]; then
        ok "clipboard shims up to date ($CLIPBOARD_BIN)"
        return 0
    fi

    if ((DRY_RUN)); then
        act "would install the clipboard shims in $CLIPBOARD_BIN"
        return 0
    fi

    mkdir -p "$CLIPBOARD_BIN" || die "could not create $CLIPBOARD_BIN"
    printf '%s\n' "$want" >"$CLIPBOARD_BIN/xclip.tmp"
    chmod 700 "$CLIPBOARD_BIN/xclip.tmp"
    mv -f "$CLIPBOARD_BIN/xclip.tmp" "$CLIPBOARD_BIN/xclip"
    cp -f "$CLIPBOARD_BIN/xclip" "$CLIPBOARD_BIN/wl-paste"
    chmod 700 "$CLIPBOARD_BIN/wl-paste"
    CHANGED=$((CHANGED + 1))
    ok "clipboard shims installed ($CLIPBOARD_BIN)"
}
