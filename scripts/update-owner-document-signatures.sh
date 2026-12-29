#!/bin/sh
set -eu

dir=${PGCONNECT_CLAMAV_DIR:-"$HOME/.pgconnect/clamav"}
freshclam=${PGCONNECT_FRESHCLAM_BIN:-/opt/homebrew/bin/freshclam}
sigtool=${PGCONNECT_SIGTOOL_BIN:-/opt/homebrew/bin/sigtool}

umask 077
"$freshclam" --config-file="$dir/freshclam.conf" --daemon-notify="$dir/clamd.conf" --stdout
if [ -f "$dir/database/daily.cld" ]; then
    database="$dir/database/daily.cld"
else
    database="$dir/database/daily.cvd"
fi
info=$("$sigtool" --info "$database")
version=$(printf '%s\n' "$info" | awk '$1 == "Version:" {print $2; exit}')
case "$version" in
    ''|*[!0-9]*) echo "Cannot determine ClamAV daily database version" >&2; exit 1 ;;
esac
if [ "$version" = 0 ]; then
    echo "Invalid ClamAV daily database version" >&2
    exit 1
fi
status=$(mktemp "$dir/.update-status.XXXXXXXX")
trap 'rm -f "$status"' EXIT
trap 'exit 1' HUP INT TERM
printf '%s %s\n' "$(date -u +%s)" "$version" > "$status"
mv -f "$status" "$dir/update-status"
