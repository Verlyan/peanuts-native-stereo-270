#!/usr/bin/env bash
# apply_stereo270.sh — apply the reverse-landscape (#270) built-in-speaker L/R swap patch.
# Idempotent (whole-block substring checks). Backs up originals under .stereo270-backup-<timestamp>/.
# Usage: ./apply_stereo270.sh [--restore]
#   --restore  copy the newest backup back over the originals, then exit
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

say() { printf '\033[1;34m==>\033[0m %s\n' "$*"; }
ok()  { printf '\033[1;32m  ✓\033[0m %s\n' "$*"; }
warn(){ printf '\033[1;33m  !\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m  ✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ---------- --restore ----------
if [ "${1:-}" = "--restore" ]; then
  BK="$(ls -dt .stereo270-backup-* 2>/dev/null | head -1 || true)"
  [ -n "$BK" ] || die "no .stereo270-backup-* directory found"
  say "restoring from $BK"
  for f in "$BK"/*; do
    orig="${f#$BK/}"
    # backup filenames have '/' replaced by '_'; reverse it. All 8 paths have exactly 3 or 6 slashes,
    # so try the known originals explicitly instead of guessing.
    case "$orig" in
      dm_host_hle_audio.c)          dest=dm/host/hle_audio.c ;;
      dm_host_dm.h)                 dest=dm/host/dm.h ;;
      dm_host_android_jni_android.c) dest=dm/host/android/jni_android.c ;;
      android_app_src_main_java_dev_nxnative_android_Native.java)
                                    dest=android/app/src/main/java/dev/nxnative/android/Native.java ;;
      android_app_src_main_java_dev_nxnative_android_GameActivity.java)
                                    dest=android/app/src/main/java/dev/nxnative/android/GameActivity.java ;;
      dm_host_tests_t_audio_feed.c)  dest=dm/host/tests/t_audio_feed.c ;;
      dm_host_tests_Makefile)        dest=dm/host/tests/Makefile ;;
      docs_reference_audio.md)       dest=docs/reference/audio.md ;;
      *) warn "unrecognized backup $orig, skipping"; continue ;;
    esac
    cp -a "$f" "$dest"
    ok "restored $dest"
  done
  exit 0
fi

BK=".stereo270-backup-$(date +%Y%m%d-%H%M%S)"

# Whole-block presence check: exit 0 if $2 is a substring of file $1
block_present() {
  python3 - "$1" "$2" <<'PY'
import sys, io
f, block = sys.argv[1], sys.argv[2]
try:
    s = io.open(f, encoding='utf-8').read()
except FileNotFoundError:
    sys.exit(2)
sys.exit(0 if block in s else 1)
PY
}

# insert_after <file> <marker> <block>
insert_after() {
  local f="$1" marker="$2" block="$3"
  if block_present "$f" "$block"; then warn "already applied: $f"; return 0; fi
  grep -qF -- "$marker" "$f" || die "marker not found in $f: $marker"
  python3 - "$f" "$marker" "$block" <<'PY'
import sys, io
f, marker, block = sys.argv[1], sys.argv[2], sys.argv[3]
s = io.open(f, encoding='utf-8').read()
i = s.index(marker)
j = s.index('\n', i)
s = s[:j+1] + block + '\n' + s[j+1:]
io.open(f, 'w', encoding='utf-8').write(s)
PY
  ok "inserted into $f"
}

# replace_once <file> <old> <new>
replace_once() {
  local f="$1" old="$2" new="$3"
  if block_present "$f" "$new"; then warn "already applied: $f"; return 0; fi
  python3 - "$f" "$old" "$new" <<'PY'
import sys, io
f, old, new = sys.argv[1], sys.argv[2], sys.argv[3]
s = io.open(f, encoding='utf-8').read()
if old not in s:
    sys.exit("old block not found in %s" % f)
if s.count(old) != 1:
    sys.exit("old block occurs %d times in %s (expected 1)" % (s.count(old), f))
s = s.replace(old, new, 1)
io.open(f, 'w', encoding='utf-8').write(s)
PY
  ok "replaced block in $f"
}

HA="dm/host/hle_audio.c"
DMH="dm/host/dm.h"
JNI="dm/host/android/jni_android.c"
JNIN="android/app/src/main/java/dev/nxnative/android/Native.java"
GA="android/app/src/main/java/dev/nxnative/android/GameActivity.java"
FEED="dm/host/tests/t_audio_feed.c"
MK="dm/host/tests/Makefile"
DOC="docs/reference/audio.md"

for f in "$HA" "$DMH" "$JNI" "$JNIN" "$GA" "$FEED" "$MK" "$DOC"; do
  [ -f "$f" ] || die "required file not found: $f"
done
mkdir -p "$BK"
cp -a --parents "$HA" "$DMH" "$JNI" "$JNIN" "$GA" "$FEED" "$MK" "$DOC" "$BK"/ 2>/dev/null || {
  # fallback for old cp without --parents: flatten
  for f in "$HA" "$DMH" "$JNI" "$JNIN" "$GA" "$FEED" "$MK" "$DOC"; do
    cp -a "$f" "$BK/$(echo "$f" | tr '/' '_')"
  done
}
say "backups in $BK"

# ================= 1. hle_audio.c : atomics + setters =================
BLOCK_C='// #270: with the built-in speakers the physical left/right is mirrored by Surface.ROTATION_270 (reverse-landscape), so the played L/R is swapped.
// Two inputs, one derived flag: g_rotation is stored by the motionRotation JNI body, g_builtin_speaker by Native.setAudioBuiltinSpeaker from the
// AudioDeviceCallback. Both setters recompute g_swap; the AAudio callback reads it with one relaxed load, no lock and no Android call on the RT thread.
static _Atomic int  g_rotation;          // Surface.ROTATION_0/90/180/270 as 0/1/2/3
static _Atomic bool g_builtin_speaker;
static _Atomic bool g_swap;
static void audio_swap_update(void) {
    bool s = atomic_load_explicit(&g_rotation, memory_order_relaxed) == 3 &&   // Surface.ROTATION_270
             atomic_load_explicit(&g_builtin_speaker, memory_order_relaxed);
    atomic_store_explicit(&g_swap, s, memory_order_relaxed);
}
void nxhost_audio_set_rotation(int rotation) {
    atomic_store_explicit(&g_rotation, rotation, memory_order_relaxed);
    audio_swap_update();
}
void nxhost_audio_set_builtin_speaker(bool on) {
    atomic_store_explicit(&g_builtin_speaker, on, memory_order_relaxed);
    audio_swap_update();
}'
insert_after "$HA" '#include <unistd.h>' "$BLOCK_C" || true
block_present "$HA" 'static _Atomic bool g_swap;' || die "hle_audio.c: atomics not present after insert"

# ================= 1b. hle_audio.c : 2-ch swap =================
OLD2='    if (a->ch != 6) return pull_x(a, dst, bytes, pad);'
NEW2='    if (a->ch != 6) {
        uint64_t n = pull_x(a, dst, bytes, pad);
        if (atomic_load_explicit(&g_swap, memory_order_relaxed)) {   // #270: the built-in speakers, reverse-landscape
            int16_t *s = (int16_t *)dst;
            for (uint64_t i = 0; i + 1 < n / 2; i += 2) { int16_t t = s[i]; s[i] = s[i + 1]; s[i + 1] = t; }
        }
        return n;
    }'
replace_once "$HA" "$OLD2" "$NEW2"

# ================= 1c. hle_audio.c : 6-ch swap =================
OLD6='            *out++ = (int16_t)(l > 32767 ? 32767 : l < -32768 ? -32768 : l);'
NEW6='            if (atomic_load_explicit(&g_swap, memory_order_relaxed)) { int64_t t = l; l = r; r = t; }   // #270: after the downmix, what the user hears
            *out++ = (int16_t)(l > 32767 ? 32767 : l < -32768 ? -32768 : l);'
replace_once "$HA" "$OLD6" "$NEW6"

# ================= 2. dm.h : declarations =================
BLOCK_H='
// hle_audio.c: the built-in speakers'"'"' L/R is swapped in reverse-landscape (#270)
void nxhost_audio_set_rotation(int rotation);
void nxhost_audio_set_builtin_speaker(bool on);'
if block_present "$DMH" 'void nxhost_audio_set_rotation(int rotation);'; then
  warn "already applied: $DMH"
elif grep -q 'dm_audio_suspend' "$DMH"; then
  insert_after "$DMH" 'dm_audio_suspend' "$BLOCK_H"
else
  printf '%s\n' "$BLOCK_H" >> "$DMH"
  ok "appended to $DMH"
fi
block_present "$DMH" 'void nxhost_audio_set_rotation(int rotation);' || die "dm.h: declarations not present"

# ================= 3. jni_android.c =================
OLD_J='static void j_motion_rotation(JNIEnv *env, jclass c, jint r) { (void)env; (void)c; nxhost_motion_rotation(r); }'
NEW_J='static void j_motion_rotation(JNIEnv *env, jclass c, jint r) {
    (void)env; (void)c;
    nxhost_audio_set_rotation(r);   // #270: the built-in speakers'"'"' L/R follows the screen'"'"'s physical side
    nxhost_motion_rotation(r);
}
static void j_set_audio_builtin_speaker(JNIEnv *env, jclass c, jboolean on) { (void)env; (void)c; nxhost_audio_set_builtin_speaker(on == JNI_TRUE); }'
replace_once "$JNI" "$OLD_J" "$NEW_J"

OLD_REG='    {"motionRotation", "(I)V", (void *)j_motion_rotation},'
NEW_REG='    {"motionRotation", "(I)V", (void *)j_motion_rotation},
    {"setAudioBuiltinSpeaker", "(Z)V", (void *)j_set_audio_builtin_speaker},'
replace_once "$JNI" "$OLD_REG" "$NEW_REG"

# ================= 4. Native.java =================
BLOCK_N='

    /** The active audio output is the built-in speaker, and nothing else (GameActivity'"'"'s AudioDeviceCallback): the host then swaps L/R in reverse-landscape (#270). */
    static native void setAudioBuiltinSpeaker(boolean on);'
insert_after "$JNIN" 'static native void motionRotation(int rotation);' "$BLOCK_N" || true
block_present "$JNIN" 'static native void setAudioBuiltinSpeaker(boolean on);' || die "Native.java: declaration not present"

# ================= 5. GameActivity.java =================
BLOCK_GA='

    /** The active output is the built-in speakers and nothing else: the host then swaps L/R in reverse-landscape (#270). */
    private void updateAudioRoute() {
        boolean external = false, speaker = false;
        if (audio != null) for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) speaker = true;
            else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                     t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE ||
                     t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                     t == AudioDeviceInfo.TYPE_HEARING_AID) external = true;
        }
        Native.setAudioBuiltinSpeaker(speaker && !external);
    }'
if block_present "$GA" 'private void updateAudioRoute()'; then
  warn "already applied: $GA (method)"
else
  python3 - "$GA" "$BLOCK_GA" <<'PY'
import sys, io
f, block = sys.argv[1], sys.argv[2]
s = io.open(f, encoding='utf-8').read()
m = '    private boolean requestFocus()'
if m not in s: sys.exit("requestFocus() marker not found")
i = s.index(m)
s = s[:i] + block + '\n\n' + s[i:]
io.open(f, 'w', encoding='utf-8').write(s)
PY
  ok "GameActivity.java: updateAudioRoute inserted"
fi

OLD_RR='else ui.post(() -> routeReady = true);'
NEW_RR='else ui.post(() -> { routeReady = true; updateAudioRoute(); });   // #270: the built-in speakers, once the callback is live'
replace_once "$GA" "$OLD_RR" "$NEW_RR"

OLD_ADD='@Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { if (routeReady) Native.audioRouteChanged(); }'
NEW_ADD='@Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) { if (routeReady) { Native.audioRouteChanged(); updateAudioRoute(); } }   // #270'
replace_once "$GA" "$OLD_ADD" "$NEW_ADD"

OLD_REM='@Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { if (routeReady) Native.audioRouteChanged(); }'
NEW_REM='@Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) { if (routeReady) { Native.audioRouteChanged(); updateAudioRoute(); } }   // #270'
replace_once "$GA" "$OLD_REM" "$NEW_REM"

# ================= 6a. t_audio_feed.c =================
BLOCK_FEED='    // #270: with the built-in speakers in reverse-landscape the stereo L/R is exchanged; any other rotation, or another route, leaves it
    setup(0); memset(out, 0x55, sizeof out);
    nxhost_audio_set_rotation(3); nxhost_audio_set_builtin_speaker(true);   // Surface.ROTATION_270, built-in speakers
    aa_render(NULL, &O, out, BURST);
    for (int f = 0; f < NB * BF; f++) assert(out[f * 2] == 7070 && out[f * 2 + 1] == 10000 + 7070);
    setup(0); memset(out, 0x55, sizeof out);
    nxhost_audio_set_rotation(1); nxhost_audio_set_builtin_speaker(true);   // Surface.ROTATION_90: no swap
    aa_render(NULL, &O, out, BURST);
    for (int f = 0; f < NB * BF; f++) assert(out[f * 2] == 10000 + 7070 && out[f * 2 + 1] == 7070);
    setup(0); memset(out, 0x55, sizeof out);
    nxhost_audio_set_rotation(3); nxhost_audio_set_builtin_speaker(false);  // reverse-landscape, wired / Bluetooth: no swap
    aa_render(NULL, &O, out, BURST);
    for (int f = 0; f < NB * BF; f++) assert(out[f * 2] == 10000 + 7070 && out[f * 2 + 1] == 7070);
    nxhost_audio_set_rotation(0); nxhost_audio_set_builtin_speaker(false);  // neutral for the rest of the test'
MARK='    assert(atomic_load(&A.under_n) >= 1 && atomic_load(&A.under_b) == (BURST - NB * BF) * 12);'
if block_present "$FEED" 'nxhost_audio_set_builtin_speaker'; then
  warn "already applied: $FEED"
else
  grep -qF -- "$MARK" "$FEED" || die "t_audio_feed.c: anchor not found"
  python3 - "$FEED" "$MARK" "$BLOCK_FEED" <<'PY'
import sys, io
f, marker, block = sys.argv[1], sys.argv[2], sys.argv[3]
s = io.open(f, encoding='utf-8').read()
i = s.index(marker)
s = s[:i] + block + '\n' + s[i:]
io.open(f, 'w', encoding='utf-8').write(s)
PY
  ok "t_audio_feed.c: swap cases inserted"
fi

# ================= 6b. Makefile : TSAN_T =================
if python3 - "$MK" <<'PY'
import sys, io, re
s = io.open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'^TSAN_T = (.*)$', s, re.M)
sys.exit(0 if m and 't_audio_feed' in m.group(1).split() else 1)
PY
then
  warn "already applied: TSAN_T in $MK"
else
  python3 - "$MK" <<'PY'
import sys, io, re
f = sys.argv[1]
s = io.open(f, encoding='utf-8').read()
m = re.search(r'^TSAN_T = (.*)$', s, re.M)
if not m: sys.exit("TSAN_T line not found")
s = s[:m.start()] + 'TSAN_T = t_audio_feed ' + m.group(1) + s[m.end():]
io.open(f, 'w', encoding='utf-8').write(s)
PY
  ok "Makefile: t_audio_feed added to TSAN_T"
fi

# ================= 7. docs/reference/audio.md =================
if block_present "$DOC" 'Reverse-landscape L/R swap on the built-in speakers'; then
  warn "already applied: $DOC"
else
cat >> "$DOC" <<'EOF'

### Reverse-landscape L/R swap on the built-in speakers

**Symptom.** On the phone's built-in speakers, in reverse-landscape (`Surface.ROTATION_270`, the USB-C edge on the left), left and right are inverted: a sound on the screen's left plays through the physical right speaker. `ROTATION_90`, portrait, and any wired / USB / Bluetooth route are correct.

**Cause.** `ROTATION_270` is a half turn between the two landscape sides, and the built-in speakers' physical channels do not follow it; the game's PCM is L/R as the guest wrote it.

**Fix.** `hle_audio.c` swaps the stereo pair in `pull_device_x`, after the six-channel downmix, when `g_swap` is set. `g_swap` is `rotation == ROTATION_270 && built_in_speaker`, recomputed in `nxhost_audio_set_rotation` (called from `motionRotation`) and `nxhost_audio_set_builtin_speaker` (called from `GameActivity`'s `AudioDeviceCallback`); the AAudio callback reads one relaxed atomic. Only the built-in speakers take the swap — a wired, USB or Bluetooth route keeps the game's channels.

**Found on** the Samsung Galaxy Z Fold 5 with a GameSir X5 Lite (USB-C on the left), no external audio route.
EOF
ok "docs/reference/audio.md: section appended"
fi

# ================= verify =================
say "verifying"
fail=0
chk() { block_present "$1" "$2" && ok "$1" || { warn "MISSING in $1: $2"; fail=1; }; }
chk "$HA" 'static _Atomic bool g_swap;'
chk "$HA" 'void nxhost_audio_set_rotation(int rotation)'
chk "$HA" 'if (atomic_load_explicit(&g_swap, memory_order_relaxed)) { int64_t t = l; l = r; r = t; }'
chk "$DMH" 'void nxhost_audio_set_builtin_speaker(bool on);'
chk "$JNI" 'static void j_set_audio_builtin_speaker'
chk "$JNI" '{"setAudioBuiltinSpeaker", "(Z)V", (void *)j_set_audio_builtin_speaker}'
chk "$JNIN" 'static native void setAudioBuiltinSpeaker(boolean on);'
chk "$GA" 'private void updateAudioRoute()'
chk "$GA" 'routeReady = true; updateAudioRoute();'
chk "$GA" 'onAudioDevicesAdded(AudioDeviceInfo[] d) { if (routeReady) { Native.audioRouteChanged(); updateAudioRoute(); } }'
chk "$GA" 'onAudioDevicesRemoved(AudioDeviceInfo[] d) { if (routeReady) { Native.audioRouteChanged(); updateAudioRoute(); } }'
chk "$FEED" 'nxhost_audio_set_builtin_speaker'
chk "$MK" 't_audio_feed'
chk "$DOC" 'Reverse-landscape L/R swap on the built-in speakers'
[ "$fail" -eq 0 ] || die "verification failed; see above. Backups in $BK (./apply_stereo270.sh --restore)"
say "done — all edits applied"

if [ -f dm/tools/docs_symptoms.py ]; then
  say "running docs_symptoms.py"
  python3 dm/tools/docs_symptoms.py || warn "docs_symptoms.py reported an issue"
fi

cat <<EOF

Next steps (from the repo root):
  make -C dm/host/tests GAME=<base title id> t_audio_feed audio-feed
  make -C dm/host/tests GAME=<base title id> run
  make -C dm/host/tests GAME=<base title id> tsan-threads
Then a short phone run per AGENTS.md (test app dev.nxnative.android, ~20 s roaming; Turnip via DM_VK_DRIVER; force-stop after).

Backups: $BK
Restore: ./apply_stereo270.sh --restore
EOF