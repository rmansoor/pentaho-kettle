#!/bin/sh
# ******************************************************************************
#
# Pentaho
#
# Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
#
# Use of this software is governed by the Business Source License included
# in the LICENSE.TXT file.
#
# Change Date: 2030-06-15
# ******************************************************************************



# OS specific support.
darwin=false;
case "$(uname -s)" in
  Darwin*)
    darwin=true
    ;;
esac

BASEDIR="`dirname $0`"
cd "$BASEDIR"
DIR="`pwd`"
cd - > /dev/null
OPT="$OPT -Dorg.mortbay.util.URI.charset=UTF-8"
if [ ! "x$JAAS_LOGIN_MODULE_CONFIG" = "x" -a ! "x$JAAS_LOGIN_MODULE_NAME" = "x" ]; then
	OPT="$OPT -Djava.security.auth.login.config=\"$JAAS_LOGIN_MODULE_CONFIG\""
	OPT="$OPT -Dloginmodulename=\"$JAAS_LOGIN_MODULE_NAME\""
fi
if [ "${darwin}" = "true" ]; then
  OPT="$OPT -Djava.awt.headless=true"
fi
# When the worker runs out of memory, leave a marker: the Tray plugin reports it when the worker starts again, so the
# runs Tray lost say why. Set TRAY_OOM_MARKER to put it elsewhere. Skipped when OPT or PENTAHO_DI_JAVA_OPTIONS already
# sets -XX:OnOutOfMemoryError, and, with a warning, for a path with ' " $ ` or \ in it: spoon.sh evaluates OPT.
case "$OPT $PENTAHO_DI_JAVA_OPTIONS" in
  *OnOutOfMemoryError=*) ;;
  *)
    if [ "x$TRAY_OOM_MARKER" = "x" ]; then
      TRAY_OOM_MARKER="${KETTLE_HOME:-$HOME}/.kettle/tray-worker.oom"
    fi
    case "$TRAY_OOM_MARKER" in
      *\'*|*\"*|*\$*|*\`*|*\\*)
        echo "Tray: no out-of-memory marker, as its path has one of ' \" \$ \` \\ in it; set TRAY_OOM_MARKER to another path" >&2
        ;;
      *)
        OPT="$OPT \"-XX:OnOutOfMemoryError=touch '$TRAY_OOM_MARKER'\" \"-Dtray.oom.marker=$TRAY_OOM_MARKER\""
        ;;
    esac
    ;;
esac
export OPT
"$DIR/spoon.sh" -main org.pentaho.di.www.Carte "$@"
