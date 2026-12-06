# Clipboard and image paste on Termux

Freebuff's Linux clipboard code shells out to `xclip`, `xsel` and `wl-paste`.
Termux has none of them, and even a helper that spoke to Android directly could
not read the clipboard: since Android 10 only the focused app may call
`ClipboardManager.getPrimaryClip()`, and the process Freebuff spawns is not the
focused app. Pasting text with the terminal's own paste action still worked;
pasting an image did nothing, because an image is not text the terminal can
inject.

The installer adds two shims and the companion app supplies the focused read:

```
freebuff ──> xclip / wl-paste shim ──> termux-open ──> ClipboardRelayActivity
                    │                                        │
                    └──── $TMPDIR/freebuff-clipboard <──────┘
                          (private copy)         /sdcard/Android/media/
                                                 <app>/freebuff-clipboard
```

`lib/clipboard.sh` renders the shims into
`$PREFIX/lib/freebuff-native/clipboard/bin/{xclip,wl-paste}`, and
`lib/wrapper.sh` puts that directory first on the wrapper's `PATH`. The shims
are not general-purpose clipboard tools; they implement only the calls
Freebuff makes.

## What the shims answer

The xclip shim understands `-o`/`-out`, `-selection`/`-sel` and
`-t`/`-target`. The wl-paste shim understands `--list-types`, `--type` and
`--no-newline`. Anything else exits non-zero, which is how Freebuff's fallbacks
behave when the desktop tools are absent.

| Freebuff asks | Shim answers |
| --- | --- |
| `xclip -t TARGETS -o` | `TARGETS`, then one MIME type per available file |
| `wl-paste --list-types` | the MIME types only |
| `xclip -t text/uri-list -o` | the contents of `clipboard.uri`, or exit 1 |
| `xclip -o` / `wl-paste --type text/plain` | the contents of `clipboard.txt`, or exit 1 |
| `xclip -t image/png -o` / `wl-paste --type image/png` | the bytes of `clipboard.png`, or exit 1 |
| a write (`xclip` without `-o`) | consumes stdin and exits 1, so Freebuff falls back to OSC 52 |

The relay is read-only. Copying *to* the Android clipboard is left to the
terminal's OSC 52 handling.

## The relay activity

`ClipboardRelayActivity` is a transparent, non-touchable activity that finishes
in a few hundred milliseconds. It:

1. takes window focus (the clipboard service requires it);
2. reads the primary clip, retrying a few times because focus and the clipboard
   service do not always agree in the same frame;
3. refuses a clip flagged `ClipDescription.EXTRA_IS_SENSITIVE` (API 33+);
4. copies images first, then text and `file://` URIs, then an `<img>` inside
   `text/html`.

Images are decoded and re-encoded as PNG, downsampled so neither edge exceeds
4096 px. If the decoder cannot handle the bytes (an animated image, for
example), the raw bytes are copied instead and Freebuff decides. An image clip's
text representation (usually its content URI) is deliberately not offered as
text: Freebuff would otherwise paste the URI instead of attaching the image. A
`file://` URI is returned through the URI list so Freebuff can attach the file
directly, because Termux can read it.

The result is written to the app's external media directory, one file per kind:

| file | contents |
| --- | --- |
| `status` | `token=`, `time=`, `image=image/png`, `text=1`, `uri=1`, and/or `error=` |
| `clipboard.png` | the image |
| `clipboard.txt` | the text |
| `clipboard.uri` | a `file://` URI, newline-terminated |
| `request` | the one-shot authorization described below |

`status` is published with `status.tmp` plus a rename, so the shim never reads
a half-written file. The shim copies the files into
`${TMPDIR:-$PREFIX/tmp}/freebuff-clipboard` (mode 700) and deletes the shared
copy, including the request, immediately afterwards.

## Authentication and threat model

The activity is exported. It has to be: Android will not let Termux start a
non-exported component of another app, and `termux-open` is an implicit
`ACTION_VIEW` on `freebuff-clipboard://relay?token=…`.

The launch goes through Termux's own `TermuxOpenReceiver`, which is not
exported, so only Termux can send that broadcast. That does **not** make the
activity Termux-only, because any app can start an exported activity directly.
The activity therefore checks two things:

1. `getLaunchedFromUid()` / `getLaunchedFromPackage()`, when Android records
   them. A `startActivity()` from a broadcast receiver usually records neither,
   so this is the fast path, not the normal one.
2. A one-shot request file. Immediately before `termux-open`, the shim writes
   `token=<128-bit random>\ntime=<milliseconds>` into the app's media
   directory. The activity reads and deletes it, requires the token to equal
   the one in the URI, and requires the timestamp to be within five seconds
   (with one second of future skew). The token also binds the `status` file:
   the shim ignores a status whose token is not its own, so a leftover result
   from an earlier paste cannot be returned.

The exchange directory belongs to the app because `MainActivity` creates it
while the app is in the foreground. Android's shared-storage FUSE layer reports
that app uid for every file in the directory, even files Termux creates, so the
file owner cannot be used to distinguish Termux and is not checked.

What this does and does not stop:

- It stops stale and replayed requests, and apps that can start the activity
  but cannot write the exchange directory.
- An app with broad storage access (`MANAGE_EXTERNAL_STORAGE`, or legacy
  all-files access) could forge both the request and the intent. The remaining
  defenses are that the read is one-shot, takes focus for a moment, never writes
  the clipboard, and refuses clips marked sensitive. A signature permission
  would be stronger, but Termux does not hold one this app could require.

### The permission that did not work

Declaring `android:permission="android.permission.SYSTEM_ALERT_WINDOW"` on the
activity looked promising: Termux's background-activity launches log
`BAL_ALLOW_SAW_PERMISSION`. Measured on the XPLORE 2, the launch still failed
with

```
Permission Denial: starting Intent { … cmp=…/.ClipboardRelayActivity }
from ProcessRecord{… com.termux/u0a514} requires
android.permission.SYSTEM_ALERT_WINDOW
```

Termux does not hold that permission as a component permission; the background
launch check uses the app-op separately. The attribute was removed, and the
request file is the check that matters.

## Probe timings

Freebuff gives the first probes one second and the image probes five. It calls
them in this order on every paste:

| step | command | budget |
| --- | --- | --- |
| file URI | `xclip -t text/uri-list -o` | 1 s |
| file URI fallback | `wl-paste --type text/uri-list` | 1 s |
| text | `xclip -o` | 1 s |
| text fallback | `xsel --clipboard --output` | 1 s (not installed) |
| text fallback | `wl-paste --no-newline --type text/plain` | 1 s |
| image presence | `xclip -t TARGETS -o` | 5 s |
| image presence fallback | `wl-paste --list-types` | 5 s |
| image read | `xclip -t image/png -o` | 5 s |
| image read fallback | `wl-paste --type image/png` | 5 s |

The relay itself needs roughly 1.3 s on a cold companion process: the broadcast,
process start, window focus, a 60 ms settle delay and the clipboard read. The
first one-second probe is therefore expected to be killed. That is why the shim
has a lock and a cache:

- the first probe creates `$CACHE/lock`, writes its token there, writes the
  request and opens the activity;
- a later probe reads the same token and waits for the same `status`, instead of
  opening a second activity;
- the first successful probe copies the result into the cache and sets `ready`;
- the cache is reused for three seconds, which covers Freebuff's whole burst.

A probe killed in the middle of the copy can leave a `$CACHE/.in.<pid>`
staging directory. The next probe that owns the lock removes all of them before
starting, so the private copy does not accumulate.

Measured on the Blackview XPLORE 2, Freebuff 0.2.38, with the companion app
force-stopped before the probe (cold) and a text clip:

| probe | budget | cold result |
| --- | --- | --- |
| `xclip -t text/uri-list -o` | 1 s | killed at 1015–1021 ms |
| `wl-paste --type text/uri-list` | 1 s | exit 1 after 241–306 ms |
| `xclip -o` | 1 s | the text after 108–118 ms |
| `xsel --clipboard --output` | 1 s | exit 127 immediately |
| `wl-paste --type text/plain` | 1 s | the text after 112–120 ms |
| `xclip -t TARGETS -o` | 5 s | `TARGETS` and `text/plain` after 106–115 ms |

The URI probe's timeout is not lost time: its `wl-paste` fallback takes over the
lock, and by the time Freebuff reads the text the cache is ready. A warm run
gave the same shape (text returned in 295 ms on the first burst, 108 ms for
`TARGETS`).

End-to-end in the real TUI (Freebuff 0.2.38 under tmux, companion app
force-stopped for the text case):

- `Ctrl+V` (byte `0x16`) put the seeded text into the input box;
- an empty bracketed paste (`ESC[200~ ESC[201~`) added it again;
- with an image clip, `Ctrl+V` produced the attachment chip
  `clipboard-….png`, and logcat showed `ClipboardRelayActivity` starting and
  finishing.

An empty bracketed paste is the important case for images: Termux has no text
to inject, so the TUI calls its paste handler with an empty string, which is
what makes it consult the OS clipboard.

## Failure modes

The shim fails quickly and quietly, so a missing companion app cannot make
every paste wait for a timeout.

| condition | result |
| --- | --- |
| companion app not installed | `pm list packages` check exits 1 |
| `termux-open` not on `PATH` | exit 1 |
| window focus not gained in 1.5 s | `status` has `error=no-focus` |
| clipboard inaccessible | `error=no-clipboard` |
| clip marked sensitive | `error=sensitive`, no data written |
| image cannot be decoded | raw bytes copied, advertised as `image/png` |
| no image, text or URI | `error=no-data` |
| relay threw | `error=relay-failed` |
| no external media directory | `error=no-storage` |
| no result within 4.5 s | shim exits 1 |

## Privacy and cleanup

- The activity never writes the clipboard and makes no network requests.
- Clips flagged sensitive are refused rather than copied to shared storage.
- The shared exchange files are deleted by the shim as soon as they have been
  copied; the shared `request` is also consumed by the activity.
- The private cache (`$TMPDIR/freebuff-clipboard`, mode 700) keeps the last
  result for the three-second burst and is overwritten by the next paste. It is
  not readable by other apps.
- Stale `.in.*` staging directories are removed when the next probe owns the
  lock.

## Testing

Host-only checks cover installation, repair, `--check`, `--dry-run` and the
wrapper's `PATH` order in `test/installer-test.sh`, and the manifest and
resources in `test/android-test.sh`.

On a device, the debug source set has a seed activity and a content provider
that are never included in a release build:

```bash
# text clip
adb shell am start -W -n io.github.mbanucu.freebuffnative/.ClipboardSeedActivity \
    --es text 'relay text test'

# image clip (the app can read its own external media directory)
adb push test.png /sdcard/Android/media/io.github.mbanucu.freebuffnative/seed-source.png
adb shell am start -W -n io.github.mbanucu.freebuffnative/.ClipboardSeedActivity \
    --es path /sdcard/Android/media/io.github.mbanucu.freebuffnative/seed-source.png
```

Then run Freebuff's probes by hand, from a shell whose `PATH` starts with the
shim directory (the generated wrapper does this):

```bash
timeout 1 xclip -selection clipboard -t text/uri-list -o   # expected: timeout
timeout 1 wl-paste --type text/uri-list                    # expected: exit 1
timeout 1 xclip -selection clipboard -o                    # expected: the text
timeout 5 xclip -selection clipboard -t TARGETS -o         # expected: TARGETS + text/plain
```

For an image clip, `TARGETS` must list `image/png`, and
`xclip -selection clipboard -t image/png -o > out.png` must produce a decodable
PNG. The APK installs over the existing one; the installer must be re-run after
changing `lib/clipboard.sh`, because the shims live in `$PREFIX`.

## Files

| path | role |
| --- | --- |
| `lib/clipboard.sh` | renders and installs the shims; `ensure_clipboard`/`check_clipboard` |
| `lib/wrapper.sh` | exports `PATH="$CLIPBOARD_BIN:$PATH"` |
| `android/…/ClipboardRelayActivity.java` | the focus-taking read and the request/token check |
| `android/…/MainActivity.java` | creates the exchange directory in the foreground |
| `android/app/src/debug/…` | seed activity and provider used only for device testing |
| `android/app/src/main/AndroidManifest.xml` | exports the relay for the `freebuff-clipboard` scheme |
| `android/app/src/main/res/values/themes.xml` | the transparent relay theme |
