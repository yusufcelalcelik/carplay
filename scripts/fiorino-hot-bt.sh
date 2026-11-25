#!/bin/bash
# Fiorino hot btstack: Bluetooth yigitini (:btstack) derleyip Wi-Fi ile teybe yukler; teyp APK'yi yeniden kurmadan
# dongle yigitini yeni kodla yeniden baslatir (birkac saniye). Sonra "UsbBT:" log satirlarini ~20 sn izler.
#
#   scripts/fiorino-hot-bt.sh [-i IP[:PORT]] [-p PIN] [-t SANIYE]    # derle + yukle + logu izle
#   scripts/fiorino-hot-bt.sh --build-only                           # yalnizca derle, dosya yolunu yazdir
#   scripts/fiorino-hot-bt.sh [-i IP] [-p PIN] --reset               # sicak arsivi sil, APK'daki yigina don
#
# Teyp ayarlari > Teşhis: "Wi-Fi hata ayıklama" ve "OTA güncelleme" acik olmali. Uygulamadaki btstack API surumu
# (BtStackApi.VERSION) ile arsivin surumu uyusmazsa teyp arsivi reddeder; o durumda tam APK gerekir (fiorino-ota.sh).
# Ortam: FIORINO_IP, FIORINO_PIN, FIORINO_BUILD_DIR (bosluksuz kopya; varsayilan /private/tmp/claude-501/combined-build),
#        ANDROID_HOME, FIORINO_NDK_VERSION
set -u
PORT=8765
IP="${FIORINO_IP:-}"
PIN="${FIORINO_PIN:-}"
TYPE="_fiorinodebug._tcp"
TAIL_S=20
MODE=hot
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD_DIR="${FIORINO_BUILD_DIR:-/private/tmp/claude-501/combined-build}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
NDK="${FIORINO_NDK_VERSION:-28.2.13676358}"

usage() { sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }
ARGS=()
for a in "$@"; do case "$a" in --build-only) MODE=build ;; --reset) MODE=reset ;; *) ARGS+=("$a") ;; esac; done
set -- ${ARGS[@]+"${ARGS[@]}"}
while getopts "i:p:t:h" opt; do
  case "$opt" in i) IP="$OPTARG" ;; p) PIN="$OPTARG" ;; t) TAIL_S="$OPTARG" ;; h) usage 0 ;; *) usage 1 ;; esac
done
case "$IP" in *:*) PORT="${IP##*:}"; IP="${IP%%:*}" ;; esac

JAR=""
build() {
  command -v python3 > /dev/null || { echo "python3 gerekli." >&2; return 1; }
  local d8 platform
  d8="$(ls -d "$SDK"/build-tools/*/d8 2> /dev/null | sort -V | tail -1)"
  platform="$(ls -d "$SDK"/platforms/android-*/android.jar 2> /dev/null | sort -V | tail -1)"
  [ -x "$d8" ] || { echo "d8 bulunamadi ($SDK/build-tools)." >&2; return 1; }
  [ -f "$platform" ] || { echo "android.jar bulunamadi ($SDK/platforms)." >&2; return 1; }

  # ndk-build bosluklu yolda bozulur: bosluksuz bir kopyadan derlenir.
  mkdir -p "$BUILD_DIR" && rsync -a --delete --exclude build --exclude .gradle --exclude .git --exclude .cxx "$ROOT/" "$BUILD_DIR/" || return 1
  echo "Derleniyor (:btstack, $BUILD_DIR) ..." >&2
  (cd "$BUILD_DIR" && ./gradlew --offline "-PfiorinoNdkVersion=$NDK" :btstack:jar :btstack:hotClasspath -q) 2>&1 | grep -v '^Detected available locales\|^Building from commit' >&2
  local jar cp="$BUILD_DIR/btstack/build/hot/classpath.txt"
  jar="$(ls -t "$BUILD_DIR"/btstack/build/libs/*.jar 2> /dev/null | head -1)"
  [ -f "$jar" ] && [ -f "$cp" ] || { echo "Gradle derlemesi basarisiz." >&2; return 1; }

  local out="$BUILD_DIR/btstack/build/hot" work
  work="$(mktemp -d)"
  cp "$jar" "$work/in.jar"
  zip -q -d "$work/in.jar" 'com/andrerinas/openheadunit/btstack/harness/*' > /dev/null 2>&1 || true
  local cpargs=() line
  while IFS= read -r line; do [ -n "$line" ] && cpargs+=(--classpath "$line"); done < "$cp"
  # Yalnizca btstack siniflari dexlenir; Kotlin stdlib uygulamada zaten var (siniflar --classpath ile cozulur, cikisa girmez).
  "$d8" --release --min-api 25 --lib "$platform" ${cpargs[@]+"${cpargs[@]}"} --output "$work" "$work/in.jar" > "$work/d8.log" 2>&1 \
    || { cat "$work/d8.log" >&2; echo "d8 basarisiz." >&2; return 1; }
  [ -f "$work/classes.dex" ] || { echo "d8 classes.dex uretmedi." >&2; return 1; }
  local api rev dirty=""
  api="$(sed -n 's/.*const val VERSION = \([0-9][0-9]*\).*/\1/p' "$ROOT/btstack/src/main/kotlin/com/andrerinas/openheadunit/btstack/Api.kt" | head -1)"
  [ -n "$api" ] || { echo "BtStackApi.VERSION okunamadi." >&2; return 1; }
  rev="$(git -C "$ROOT" rev-parse --short HEAD 2> /dev/null || echo nogit)"
  [ -z "$(git -C "$ROOT" status --porcelain 2> /dev/null)" ] || dirty="-dirty"
  mkdir -p "$out"
  JAR="$out/btstack-hot.jar"
  python3 - "$work/classes.dex" "$JAR" "$api" "$rev$dirty-$(date -u +%Y%m%dT%H%M%SZ)" <<'PY'
import sys, zipfile
dex, out, api, build = sys.argv[1:5]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
    z.writestr("fiorino-hot.properties", "api=%s\nbuild=%s\n" % (api, build))
PY
  local rc=$?
  rm -rf "$work"
  [ $rc -eq 0 ] || return 1
  echo "Hazir: $JAR ($(( $(stat -f%z "$JAR" 2> /dev/null || stat -c%s "$JAR") / 1024 )) KB, api $api, build $rev$dirty)" >&2
}

if [ "$MODE" = build ]; then build || exit 1; echo "$JAR"; exit 0; fi

run_dnssd() { local secs="$1"; shift; local out; out="$(mktemp)"; "$@" > "$out" 2>&1 & local pid=$!; sleep "$secs"; kill "$pid" 2> /dev/null; wait "$pid" 2> /dev/null; cat "$out"; rm -f "$out"; }
discover() {
  command -v dns-sd > /dev/null || return 1
  echo "Aranıyor: $TYPE ..." >&2
  local name host
  name="$(run_dnssd 4 dns-sd -B "$TYPE" local. | awk '$2 == "Add" { n = ""; for (i = 7; i <= NF; i++) n = n (i > 7 ? " " : "") $i; print n; exit }')"
  [ -n "$name" ] || return 1
  host="$(run_dnssd 3 dns-sd -L "$name" "$TYPE" local. | sed -n 's/.*can be reached at \(.*\):\([0-9]*\) (interface.*/\1 \2/p' | head -1)"
  [ -n "$host" ] || return 1
  PORT="${host##* }"; host="${host% *}"
  IP="$(run_dnssd 3 dns-sd -G v4 "$host" | awk '$2 == "Add" { print $6; exit }')"
  [ -n "$IP" ]
}

[ "$MODE" = reset ] || build || exit 1
if [ -z "$IP" ]; then
  discover || { printf "Teyp IP adresi: " >&2; read -r IP; case "$IP" in *:*) PORT="${IP##*:}"; IP="${IP%%:*}" ;; esac; }
fi
[ -n "$IP" ] || { echo "IP yok." >&2; exit 1; }
[ -n "$PIN" ] || { printf "PIN: " >&2; read -r PIN; }
BASE="http://$IP:$PORT"

jget() { python3 -c 'import sys,json
try: d=json.load(sys.stdin)
except Exception: sys.exit(0)
for k in sys.argv[1].split("."):
    d = d.get(k) if isinstance(d, dict) else None
print("" if d is None else d)' "$1"; }
curl -sS --connect-timeout 4 --max-time 8 -H "X-Pin: $PIN" "$BASE/status" > /dev/null 2>&1 || { echo "Teybe ulasilamadi / PIN hatali ($BASE)." >&2; exit 1; }

# Logu istekten ONCE acmak, yeniden baslatma satirlarinin kacmamasi icin.
curl -sSN --max-time "$((TAIL_S + 15))" -H "X-Pin: $PIN" "$BASE/logs/stream?backlog=0" 2> /dev/null \
  | sed -u 's/^data: //' | grep --line-buffered 'UsbBT:' &
STREAM_PID=$!
sleep 1

if [ "$MODE" = reset ]; then
  RESP="$(curl -sS --connect-timeout 5 -X POST -H "X-Pin: $PIN" "$BASE/hot/btstack/reset")" || { echo "Istek basarisiz." >&2; kill "$STREAM_PID" 2> /dev/null; exit 1; }
else
  SHA="$(shasum -a 256 "$JAR" | awk '{print $1}')"
  echo "Yukleniyor: $BASE/hot/btstack ..." >&2
  RESP="$(curl -sS --connect-timeout 5 -X POST -H "X-Pin: $PIN" -H "Content-Type: application/octet-stream" --data-binary "@$JAR" "$BASE/hot/btstack")" \
    || { echo "Yukleme basarisiz." >&2; kill "$STREAM_PID" 2> /dev/null; exit 1; }
fi
ERR="$(printf '%s' "$RESP" | jget error)"
[ -z "$ERR" ] || { echo "Teyp reddetti: $ERR" >&2; kill "$STREAM_PID" 2> /dev/null; exit 1; }
if [ "$MODE" = hot ]; then
  [ "$(printf '%s' "$RESP" | jget sha256)" = "$SHA" ] || { echo "SHA-256 uyusmuyor (teyp $(printf '%s' "$RESP" | jget sha256), yerel $SHA)." >&2; kill "$STREAM_PID" 2> /dev/null; exit 1; }
  echo "Yuklendi, sha256 dogrulandi (${SHA:0:12}...). $(printf '%s' "$RESP" | jget restart)" >&2
else
  echo "Sifirlandi. $(printf '%s' "$RESP" | jget restart)" >&2
fi
echo "UsbBT: loglari ${TAIL_S} sn izleniyor ..." >&2
sleep "$TAIL_S"
kill "$STREAM_PID" 2> /dev/null; wait "$STREAM_PID" 2> /dev/null
echo "Durum: $(curl -sS --max-time 8 -H "X-Pin: $PIN" "$BASE/hot/btstack" 2> /dev/null)" >&2
