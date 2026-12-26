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
# Starts a Helix worker: Carte with the Tray plugin, using worker.properties next to this script (or the file in
# HELIX_WORKER_PROPERTIES). Runs in the foreground; the service (helix-worker.service) starts it again when it stops,
# also after running out of memory (-XX:+ExitOnOutOfMemoryError).

DIR=$(cd "$(dirname "$0")" && pwd) || exit 1
PROPS="${HELIX_WORKER_PROPERTIES:-$DIR/worker.properties}"

fail() {
  echo "helix-worker: $*" >&2
  exit 1
}
warn() {
  echo "helix-worker: $*" >&2
}

# The value of a key in worker.properties; the last one wins, spaces around it are dropped.
prop() {
  [ -r "$PROPS" ] || return 0
  key=$(printf '%s' "$1" | sed 's/\./\\./g')
  sed -n "s/^[[:space:]]*$key[[:space:]]*[=:][[:space:]]*//p" "$PROPS" | tail -n 1 | sed 's/[[:space:]]*$//'
}

# Whether group or others may read a file.
readable_by_others() {
  mode=$(ls -ln "$1" 2>/dev/null | cut -c1-10)
  [ "$(printf '%s' "$mode" | cut -c5)" = "r" ] || [ "$(printf '%s' "$mode" | cut -c8)" = "r" ]
}

case "$DIR" in
  *\'*|*\"*|*\$*|*\`*|*\\*) fail "the package folder's path has one of ' \" \$ \` \\ in it; move it" ;;
esac

TRAY_URL="${TRAY_URL:-$(prop tray.url)}"
[ -n "$TRAY_URL" ] || fail "set tray.url in $PROPS"
case "$TRAY_URL" in
  http://?*|https://?*) ;;
  *) fail "tray.url must start with http:// or https://" ;;
esac

if [ -z "${TRAY_TOKEN:-}" ]; then
  TOKEN_FILE="$(prop tray.token.file)"
  if [ -z "$TOKEN_FILE" ] && [ -f "$DIR/work/tray.token" ]; then
    TOKEN_FILE="$DIR/work/tray.token"
  fi
  if [ -n "$TOKEN_FILE" ]; then
    [ -r "$TOKEN_FILE" ] || fail "can't read tray.token.file $TOKEN_FILE"
    TRAY_TOKEN=$(head -n 1 "$TOKEN_FILE" | tr -d '\r' | sed 's/[[:space:]]*$//')
    readable_by_others "$TOKEN_FILE" && warn "the token file $TOKEN_FILE is readable by others; chmod 600 it"
  else
    TRAY_TOKEN="$(prop tray.token)"
    if [ -n "$TRAY_TOKEN" ] && readable_by_others "$PROPS"; then
      warn "the registration token is in $PROPS, which is readable by others; move it to a token file (tray.token.file)"
    fi
  fi
fi
[ -n "$TRAY_TOKEN" ] || fail "no registration token: run install-service.sh, set TRAY_TOKEN, or set tray.token.file in $PROPS"

TRAY_WORKER_ID="${TRAY_WORKER_ID:-$(prop worker.id)}"
TRAY_WORKER_ID="${TRAY_WORKER_ID:-$(hostname -s 2>/dev/null || hostname)}"
printf '%s' "$TRAY_WORKER_ID" | grep -Eq '^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$' \
  || fail "worker.id may have letters, digits, dot, dash and underscore only"

BIND="$(prop bind)"
BIND="${BIND:-0.0.0.0}"
printf '%s' "$BIND" | grep -Eq '^[A-Za-z0-9.:_-]+$' || fail "bind must be an address or a host name"
PORT="$(prop port)"
PORT="${PORT:-8081}"
printf '%s' "$PORT" | grep -Eq '^[0-9]{1,5}$' && [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] \
  || fail "port must be a number from 1 to 65535"

if [ -z "${TRAY_ADVERTISED_URL:-}" ]; then
  TRAY_ADVERTISED_URL="$(prop advertised.url)"
  TRAY_ADVERTISED_URL="${TRAY_ADVERTISED_URL:-http://$(hostname -f 2>/dev/null || hostname):$PORT}"
fi

SLOTS="$(prop slots)"
if [ -n "$SLOTS" ]; then
  printf '%s' "$SLOTS" | grep -Eq '^[1-9][0-9]*$' || fail "slots must be a whole number above 0"
  TRAY_SLOTS="$SLOTS"
  export TRAY_SLOTS
fi
LABELS="$(prop labels)"
if [ -n "$LABELS" ]; then
  TRAY_LABELS="$LABELS"
  export TRAY_LABELS
fi

HEAP="$(prop heap)"
HEAP="${HEAP:-70%}"
case "$HEAP" in
  *%)
    pct="${HEAP%\%}"
    printf '%s' "$pct" | grep -Eq '^[0-9]{1,2}$' && [ "$pct" -ge 10 ] && [ "$pct" -le 90 ] \
      || fail "heap as a share must be from 10% to 90%"
    HEAP_OPT="-XX:MaxRAMPercentage=$pct"
    ;;
  *)
    printf '%s' "$HEAP" | grep -Eq '^[1-9][0-9]*[mMgG]$' || fail "heap must be a share such as 70% or a size such as 12g"
    HEAP_OPT="-Xmx$HEAP"
    ;;
esac

KETTLE_HOME="$DIR/work"
mkdir -p "$KETTLE_HOME/.kettle" "$KETTLE_HOME/tmp" || fail "can't write to $KETTLE_HOME"

# Carte's own login (for its pages, not for Tray, which signs its calls): a random one, never the stock one.
PWD_FILE="$KETTLE_HOME/.kettle/kettle.pwd"
if [ ! -f "$PWD_FILE" ]; then
  (
    umask 077
    pw=$(LC_ALL=C tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 32)
    printf 'worker: %s\n' "$pw" > "$PWD_FILE"
  ) || fail "can't write $PWD_FILE"
fi

# Out of memory: the JVM exits, so the service starts a clean one; carte.sh adds the marker the Tray plugin reports
# when the worker is back (CWDI-451).
PENTAHO_DI_JAVA_OPTIONS="$HEAP_OPT -XX:+ExitOnOutOfMemoryError \"-Djava.io.tmpdir=$KETTLE_HOME/tmp\" ${PENTAHO_DI_JAVA_OPTIONS:-}"
TRAY_ENABLED=true
export TRAY_ENABLED TRAY_URL TRAY_TOKEN TRAY_WORKER_ID TRAY_ADVERTISED_URL KETTLE_HOME PENTAHO_DI_JAVA_OPTIONS

exec "$DIR/data-integration/carte.sh" "$BIND" "$PORT"
