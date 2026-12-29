#!/bin/sh
# *****************************************************************************
#
# Pentaho Data Integration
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

# pdi-plugins: the Plugin Manager command line for this installation (CWDI-360). It lists, installs, upgrades,
# removes and rolls back signed plugin packages (.hpk) in ./plugins; Spoon, Pan, Kitchen and Carte apply the staged
# changes at their next start. Run "pdi-plugins help" for the commands. helix-plugins-cli and helix-plugin-core
# (version ${helix-plugin-core.version}) are in lib/.
BASEDIR="`dirname $0`"
cd "$BASEDIR"
DIR="`pwd`"
cd - > /dev/null
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
case " $* " in
  *" --pdi "*) exec "$JAVA" -cp "$DIR/lib/*" org.pentaho.helix.plugins.cli.Main "$@" ;;
esac
exec "$JAVA" -cp "$DIR/lib/*" org.pentaho.helix.plugins.cli.Main --pdi "$DIR/plugins" "$@"
