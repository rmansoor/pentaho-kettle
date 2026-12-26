#!/bin/sh
# ******************************************************************************
#
# Pentaho
#
# Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
#
# Use of this software is governed by the Business Source License included
# in the LICENSE.TXT file.
#
# Change Date: 2030-06-15
# ******************************************************************************
#
# Installs the Helix worker in this folder as the systemd service helix-worker, run as its own user (no login shell).
# Run as root:   sudo ./install-service.sh
# The registration token is read from TRAY_TOKEN, from a file given with --token-file, or asked for, and kept in
# work/tray.token, readable by the worker's user only.

set -e
DIR=$(cd "$(dirname "$0")" && pwd)
USER_NAME=helix-worker
UNIT=/etc/systemd/system/helix-worker.service

fail() {
  echo "install-service: $*" >&2
  exit 1
}

TOKEN_FROM=""
while [ $# -gt 0 ]; do
  case "$1" in
    --token-file) TOKEN_FROM="$2"; shift 2 ;;
    *) fail "unknown option $1 (only --token-file FILE)" ;;
  esac
done

[ "$(id -u)" = 0 ] || fail "run it as root (sudo)"
command -v systemctl > /dev/null || fail "systemd is needed"
case "$DIR" in
  *\'*|*\"*|*\$*|*\`*|*\\*|*" "*) fail "move the package to a path without spaces, quotes, \$, \` or \\, such as /opt/helix-worker" ;;
esac
grep -Eq '^[[:space:]]*tray\.url[[:space:]]*[=:][[:space:]]*https?://' "$DIR/worker.properties" \
  || fail "set tray.url in $DIR/worker.properties first"

NOLOGIN=/usr/sbin/nologin
[ -x "$NOLOGIN" ] || NOLOGIN=/sbin/nologin
if ! id "$USER_NAME" > /dev/null 2>&1; then
  useradd --system --user-group --no-create-home --home-dir "$DIR/work" --shell "$NOLOGIN" "$USER_NAME"
fi

# The package belongs to root; the worker writes only to work/ and logs/.
chown -R root:root "$DIR"
chmod -R go-w "$DIR"
mkdir -p "$DIR/work" "$DIR/logs"
chown -R "$USER_NAME:$USER_NAME" "$DIR/work" "$DIR/logs"
chmod 750 "$DIR/work" "$DIR/logs"
chown "root:$USER_NAME" "$DIR/worker.properties"
chmod 640 "$DIR/worker.properties"

TOKEN_FILE="$DIR/work/tray.token"
if [ -n "$TOKEN_FROM" ]; then
  [ -r "$TOKEN_FROM" ] || fail "can't read $TOKEN_FROM"
  TOKEN=$(head -n 1 "$TOKEN_FROM")
elif [ -n "${TRAY_TOKEN:-}" ]; then
  TOKEN="$TRAY_TOKEN"
elif [ -s "$TOKEN_FILE" ] || grep -Eq '^[[:space:]]*tray\.token(\.file)?[[:space:]]*[=:][[:space:]]*[^[:space:]]' "$DIR/worker.properties"; then
  TOKEN=""
else
  [ -t 0 ] || fail "no registration token: use --token-file FILE or TRAY_TOKEN"
  printf 'Registration token (from the Tray administrator): '
  stty -echo
  read -r TOKEN
  stty echo
  echo
  [ -n "$TOKEN" ] || fail "no token given"
fi
if [ -n "$TOKEN" ]; then
  ( umask 077; printf '%s\n' "$TOKEN" > "$TOKEN_FILE" )
  chown "$USER_NAME:$USER_NAME" "$TOKEN_FILE"
  chmod 600 "$TOKEN_FILE"
fi

sed "s#@DIR@#$DIR#g" "$DIR/helix-worker.service" > "$UNIT"
chmod 644 "$UNIT"
systemctl daemon-reload
systemctl enable --now helix-worker.service

echo "Installed and started. Its log: $DIR/logs/worker.log"
echo "It appears on the Tray page as Pending until an administrator approves it."
