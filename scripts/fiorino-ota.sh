#!/bin/bash
# Fiorino OTA: APK'yi Wi-Fi ile teybe yukler, kurulumu baslatir ve yeni surum gelene kadar bekler.
#
#   scripts/fiorino-ota.sh [-i IP[:PORT]] [-p PIN] [apk]
#
# apk verilmezse scratch-2026-11-10-bd80e0 klasorundeki en yeni *.apk kullanilir.
# Teyp ayarlari > Teşhis: "OTA güncelleme" acik, ve (otomatik onay icin) "Uzaktan kontrol" erisilebilirlik hizmeti acik olmali.
# Ortam: FIORINO_IP, FIORINO_PIN, FIORINO_APK_DIR
set -u
PORT=8765
IP="${FIORINO_IP:-}"
PIN="${FIORINO_PIN:-}"
TYPE="_fiorinodebug._tcp"
APK_DIR="${FIORINO_APK_DIR:-$HOME/Library/Application Support/Claude/scratch-workspaces/c143c817-fe88-40b7-83f6-068619eaaa69/fb0aff76-93ce-4a14-9eee-7ab2cef99033/scratch-2026-11-10-bd80e0}"
WAIT_S=240

usage() { sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }
while getopts "i:p:h" opt; do
  case "$opt" in i) IP="$OPTARG" ;; p) PIN="$OPTARG" ;; h) usage 0 ;; *) usage 1 ;; esac
done
shift $((OPTIND - 1))
APK="${1:-}"
[ -n "$APK" ] || APK="$(ls -t "$APK_DIR"/*.apk 2> /dev/null | head -1)"
[ -f "$APK" ] || { echo "APK bulunamadi: '${APK}'" >&2; exit 1; }
case "$IP" in *:*) PORT="${IP##*:}"; IP="${IP%%:*}" ;; esac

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
status() { curl -sS --connect-timeout 4 --max-time 8 -H "X-Pin: $PIN" "$BASE/status" 2> /dev/null; }

SIZE=$(stat -f%z "$APK" 2> /dev/null || stat -c%s "$APK")
SHA=$(shasum -a 256 "$APK" | awk '{print $1}')
[ "$SIZE" -le $((120 * 1024 * 1024)) ] || { echo "APK 120 MB sinirini asiyor ($SIZE bayt)." >&2; exit 1; }
echo "APK: $APK ($((SIZE / 1024)) KB, sha256 ${SHA:0:12}...)" >&2
echo "Sunucu: $BASE" >&2

BEFORE="$(status)"
[ -n "$BEFORE" ] || { echo "Teybe ulasilamadi / PIN hatali." >&2; exit 1; }
B_UP="$(printf '%s' "$BEFORE" | jget uptimeS)"
B_UPD="$(printf '%s' "$BEFORE" | jget app.lastUpdateTime)"
echo "Su an: v$(printf '%s' "$BEFORE" | jget app.version) ($(printf '%s' "$BEFORE" | jget app.versionCode)) git $(printf '%s' "$BEFORE" | jget app.git) build $(printf '%s' "$BEFORE" | jget app.buildTimeMs)" >&2

NAME="$(basename "$APK")"
echo "Yukleniyor..." >&2
RESP="$(curl -sS --connect-timeout 5 --progress-bar -X POST -H "X-Pin: $PIN" -H "Content-Type: application/octet-stream" \
  --data-binary "@$APK" "$BASE/ota/upload?name=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1]))' "$NAME")")" || { echo "Yukleme basarisiz." >&2; exit 1; }
ERR="$(printf '%s' "$RESP" | jget error)"
[ -z "$ERR" ] || { echo "Teyp reddetti: $ERR" >&2; exit 1; }
RSHA="$(printf '%s' "$RESP" | jget sha256)"
[ "$RSHA" = "$SHA" ] || { echo "SHA-256 uyusmuyor (teyp $RSHA, yerel $SHA)." >&2; exit 1; }
echo "Yuklendi, sha256 dogrulandi; surum $(printf '%s' "$RESP" | jget versionName) ($(printf '%s' "$RESP" | jget versionCode))." >&2

INST="$(curl -sS --connect-timeout 5 -X POST -H "X-Pin: $PIN" "$BASE/ota/install?name=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1]))' "$(printf '%s' "$RESP" | jget name)")")"
IERR="$(printf '%s' "$INST" | jget error)"
[ -z "$IERR" ] || { echo "Kurulum baslatilamadi: $IERR" >&2; exit 1; }
echo "$(printf '%s' "$INST" | jget note)" >&2
echo "Yeni surum bekleniyor (en cok ${WAIT_S}s)..." >&2

end=$((SECONDS + WAIT_S))
while [ $SECONDS -lt $end ]; do
  sleep 4
  S="$(status)"
  [ -n "$S" ] || { printf '.' >&2; continue; }
  UP="$(printf '%s' "$S" | jget uptimeS)"; UPD="$(printf '%s' "$S" | jget app.lastUpdateTime)"
  if [ "$UPD" != "$B_UPD" ] || { [ -n "$UP" ] && [ -n "$B_UP" ] && [ "$UP" -lt "$B_UP" ]; }; then
    echo >&2
    echo "GUNCELLENDI: v$(printf '%s' "$S" | jget app.version) versionCode $(printf '%s' "$S" | jget app.versionCode) git $(printf '%s' "$S" | jget app.git) build $(printf '%s' "$S" | jget app.buildTimeMs)"
    exit 0
  fi
  B_UP="$UP"
done
echo >&2
echo "Zaman asimi: surum degismedi. Teyp ekraninda onay penceresi bekliyor olabilir; erisilebilirlik hizmetini acin. Durum: $(curl -sS -H "X-Pin: $PIN" "$BASE/ota/status" 2> /dev/null)" >&2
exit 2
