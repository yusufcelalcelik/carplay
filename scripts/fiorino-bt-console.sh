#!/bin/bash
# Fiorino Bluetooth debug console for macOS.
#
# One-time: pair the Mac with the head unit ("Fiorino Auto") in System Settings > Bluetooth.
# macOS then offers the head unit's serial port as /dev/cu.Fiorino*.
#
#   scripts/fiorino-bt-console.sh            interactive console
#   scripts/fiorino-bt-console.sh follow     stream the live log (Ctrl-C ends)
#   scripts/fiorino-bt-console.sh "tail 100" run one command and print the answer
#
# FIORINO_BT_DEVICE=/dev/cu.X overrides the device search. Not a shell: it only talks to the
# head unit's fixed console commands (help, status, tail, follow, logcat, action, ping).
set -u
dev="${FIORINO_BT_DEVICE:-}"
if [ -z "$dev" ]; then
  # Both name spellings macOS produces: Fiorino-Auto-... or FiorinoAuto...
  for d in /dev/cu.*Fiorino* /dev/cu.*fiorino*; do
    [ -e "$d" ] && dev="$d" && break
  done
fi
if [ -z "$dev" ] || [ ! -e "$dev" ]; then
  echo "No /dev/cu.*Fiorino* device. Pair the Mac with 'Fiorino Auto' first (System Settings > Bluetooth)," >&2
  echo "and make sure the head unit is on. Present serial devices:" >&2
  ls /dev/cu.* 2>/dev/null | sed 's/^/  /' >&2
  exit 1
fi
echo "using $dev" >&2

# Raw mode: no echo or CR translation by the tty; the head unit echoes nothing, so we echo locally.
# The baud rate is irrelevant for a Bluetooth link; a failing stty (some ptys) is ignored.
stty -f "$dev" 115200 raw -echo 2>/dev/null || stty -F "$dev" 115200 raw -echo 2>/dev/null || true

exec 3<>"$dev" || { echo "cannot open $dev (in use?)" >&2; exit 1; }
cat <&3 &
reader=$!
cleanup() { kill "$reader" 2>/dev/null; exec 3>&- 2>/dev/null; }
trap cleanup EXIT INT TERM

send() { printf '%s\r' "$1" >&3; }

case "${1:-}" in
  "")
    send ""
    echo "connected; type 'help'. Ctrl-D ends." >&2
    while IFS= read -r line; do send "$line"; done
    sleep 1   # let the last answer arrive when input was piped
    ;;
  follow)
    send "follow"
    wait "$reader"
    ;;
  *)
    send "$*"
    sleep "${FIORINO_BT_WAIT:-3}"
    ;;
esac
