#!/bin/bash
# Fiorino Wi-Fi hata ayiklama istemcisi (macOS). Teyptaki hata ayiklama sunucusunu (port 8765)
# dns-sd ile bulur ya da verilen IP'ye baglanir, PIN'i sorar ve loglari canli akitir.
#
#   scripts/fiorino-debug.sh                       # bul, PIN sor, canli log
#   scripts/fiorino-debug.sh -i 192.168.43.20 -p 1234 status
#   scripts/fiorino-debug.sh zip                   # fiorino-logs-<tarih>.zip indirir
#
# Komutlar: stream (varsayilan) | status | tail [N] | zip | logcat | adb | open
#           | action reconnect|restart-wifi-direct|transfer-logs|adb-probe
#           | vol N|up|down   (teyp sesi: adim N, bir adim yukari/asagi)
#           | mute on|off     (sessiz)
#           | screenlog on|off|open|perm   (teyp ekraninda log: anahtar, log ekrani, ustte gosterim izni)
# Ortam: FIORINO_IP, FIORINO_PIN
set -u
PORT=8765
IP="${FIORINO_IP:-}"
PIN="${FIORINO_PIN:-}"
TYPE="_fiorinodebug._tcp"

usage() { sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }

while getopts "i:p:h" opt; do
  case "$opt" in
    i) IP="$OPTARG" ;;
    p) PIN="$OPTARG" ;;
    h) usage 0 ;;
    *) usage 1 ;;
  esac
done
shift $((OPTIND - 1))
CMD="${1:-stream}"; [ $# -gt 0 ] && shift

# IP:PORT verilmisse ayir
case "$IP" in *:*) PORT="${IP##*:}"; IP="${IP%%:*}" ;; esac

# Gecici dns-sd cagrisi: komut sonsuza dek calistigi icin birkac saniye sonra sonlandirilir.
run_dnssd() { # saniye komut...
  local secs="$1"; shift
  local out; out="$(mktemp)"
  "$@" > "$out" 2>&1 &
  local pid=$!
  sleep "$secs"
  kill "$pid" 2> /dev/null; wait "$pid" 2> /dev/null
  cat "$out"; rm -f "$out"
}

discover() {
  command -v dns-sd > /dev/null || { echo "dns-sd bulunamadi; -i IP ile verin." >&2; return 1; }
  echo "Aranıyor: $TYPE ..." >&2
  local name
  name="$(run_dnssd 4 dns-sd -B "$TYPE" local. | awk '$2 == "Add" { n = ""; for (i = 7; i <= NF; i++) n = n (i > 7 ? " " : "") $i; print n; exit }')"
  [ -n "$name" ] || return 1
  echo "Bulundu: $name" >&2
  local host
  host="$(run_dnssd 3 dns-sd -L "$name" "$TYPE" local. | sed -n 's/.*can be reached at \(.*\):\([0-9]*\) (interface.*/\1 \2/p' | head -1)"
  [ -n "$host" ] || return 1
  PORT="${host##* }"; host="${host% *}"
  IP="$(run_dnssd 3 dns-sd -G v4 "$host" | awk '$2 == "Add" { print $6; exit }')"
  [ -n "$IP" ]
}

if [ -z "$IP" ]; then
  if ! discover; then
    echo "Otomatik bulunamadı. Teyp ve Mac aynı ağda olmalı (telefon hotspotu ya da teypin Wi-Fi Direct grubu)." >&2
    echo "Wi-Fi Direct grubuna katıldıysanız birim genellikle 192.168.49.1 adresindedir." >&2
    printf "Teyp IP adresi: " >&2; read -r IP
    case "$IP" in *:*) PORT="${IP##*:}"; IP="${IP%%:*}" ;; esac
  fi
fi
[ -n "$IP" ] || { echo "IP yok." >&2; exit 1; }
if [ -z "$PIN" ]; then printf "PIN (teyp ayarları > Teşhis veya açılış bildirimi): " >&2; read -r PIN; fi
BASE="http://$IP:$PORT"
echo "Sunucu: $BASE" >&2

get() { curl -sS --connect-timeout 5 -H "X-Pin: $PIN" "$@"; }
pretty() {
  local body; body="$(cat)"
  if command -v python3 > /dev/null && printf '%s' "$body" | python3 -m json.tool 2> /dev/null; then return; fi
  printf '%s\n' "$body"
}

case "$CMD" in
  stream)
    echo "Canlı log (Ctrl-C ile çıkış)..." >&2
    # SSE: yalnizca 'data: ' satirlari log satiridir, digerleri (id, yorum) atilir.
    get -N "$BASE/logs/stream?backlog=100" | awk '/^data: /{ sub(/^data: /, ""); print; fflush() }'
    ;;
  status) get "$BASE/status" | pretty ;;
  tail) get "$BASE/logs/tail?n=${1:-300}" ;;
  logcat) get "$BASE/logcat?n=${1:-2000}" ;;
  zip)
    f="fiorino-logs-$(date +%Y%m%d-%H%M%S).zip"
    get -o "$f" "$BASE/logs/zip" && echo "Kaydedildi: $f" >&2
    ;;
  action)
    [ $# -ge 1 ] || { echo "Kullanım: action reconnect|restart-wifi-direct|transfer-logs|adb-probe" >&2; exit 1; }
    get -X POST "$BASE/action/$1" | pretty
    ;;
  vol)
    case "${1:-}" in
      up) path="volume-up" ;;
      down) path="volume-down" ;;
      ''|*[!0-9]*) echo "Kullanım: vol N|up|down" >&2; exit 1 ;;
      *) path="volume?step=$1" ;;
    esac
    get -X POST "$BASE/action/$path" | pretty
    ;;
  mute)
    case "${1:-}" in
      on) v=1 ;;
      off) v=0 ;;
      *) echo "Kullanım: mute on|off" >&2; exit 1 ;;
    esac
    get -X POST "$BASE/action/mute?on=$v" | pretty
    ;;
  screenlog)
    case "${1:-}" in
      on) path="screen-log?on=1" ;;
      off) path="screen-log?on=0" ;;
      open) path="screen-log-open" ;;
      perm) path="overlay-permission" ;;
      *) echo "Kullanım: screenlog on|off|open|perm" >&2; exit 1 ;;
    esac
    get -X POST "$BASE/action/$path" | pretty
    ;;
  adb)
    # Teypin adbd'si TCP'de dinliyorsa dogrudan baglan.
    ep="$(get "$BASE/status" | tr ',' '\n' | sed -n 's/.*"adbEndpoints":\["\([^"]*\)".*/\1/p' | head -1)"
    if [ -n "$ep" ]; then
      case "$ep" in 127.0.0.1:*) ep="$IP:${ep##*:}" ;; esac
      echo "adb connect $ep" >&2; adb connect "$ep"
    else
      echo "Teyp adb'yi TCP'de açmıyor (adb-probe sonucu: kapalı). Ayrıntı: $0 status" >&2; exit 2
    fi
    ;;
  open) open "$BASE/#$PIN" ;;
  *) usage 1 ;;
esac
