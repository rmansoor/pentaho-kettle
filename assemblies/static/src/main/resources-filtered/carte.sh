#!/bin/sh

# *****************************************************************************
#
# Pentaho Data Integration
#
# Copyright (C) 2006 - ${copyright.year} by Hitachi Vantara : http://www.hitachivantara.com
#
# *****************************************************************************
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# *****************************************************************************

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
	OPT=$OPT" -Djava.security.auth.login.config=$JAAS_LOGIN_MODULE_CONFIG"
	OPT=$OPT" -Dloginmodulename=$JAAS_LOGIN_MODULE_NAME"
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

# Let Java take over this process instead of running as its child. Otherwise, when only this script is told to stop, as
# in a container, Carte never hears of it: it is killed without finishing its work or deregistering from Tray.
export PENTAHO_DI_EXEC_JAVA="Y"
exec "$DIR/spoon.sh" -main org.pentaho.di.www.Carte "$@"
