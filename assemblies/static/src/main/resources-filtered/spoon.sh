#!/bin/sh

# *****************************************************************************
#
# Pentaho Data Integration
#
# Copyright (C) 2005 - ${copyright.year} by Hitachi Vantara : http://www.hitachivantara.com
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

# **************************************************
# ** Set these to the location of your mozilla
# ** installation directory.  Use a Mozilla with
# ** Gtk2 and Fte enabled.
# **************************************************

# set MOZILLA_FIVE_HOME=/usr/local/mozilla
# set LD_LIBRARY_PATH=/usr/local/mozilla

# Try to guess xulrunner location - change this if you need to
MOZILLA_FIVE_HOME=$(find /usr/lib -maxdepth 1 -name xulrunner-[0-9]* | head -1)
LD_LIBRARY_PATH=${MOZILLA_FIVE_HOME}:${LD_LIBRARY_PATH}
export MOZILLA_FIVE_HOME LD_LIBRARY_PATH

# Fix for GTK Windows issues with SWT
export GDK_NATIVE_WINDOWS=1

# Fix GTK 3 issues with SWT
export SWT_GTK3=0

# Fix overlay scrollbar bug with Ubuntu 11.04
export LIBOVERLAY_SCROLLBAR=0

# Fix menus not showing up on Ubuntu 14.04's unity
# Bug in: https://bugs.launchpad.net/ubuntu/+source/unity-gtk-module/+bug/1208019
export UBUNTU_MENUPROXY=0

# Supposed spoon.sh and set-env.sh files both are located in data-integration folder  
# **************************************************
# ** Set INITIALDIR, BASEDIR AND CURRENTDIR       **
# **************************************************
INITIALDIR=`pwd`
# set absolute path to data-integration folder
BASEDIR=$( cd "$( dirname "$0" )" && pwd )
CURRENTDIR="."

. "$BASEDIR/set-pentaho-env.sh"

setPentahoEnv

# **************************************************
# ** Java version check: PDI is built for Java 17 **
# **************************************************
JAVA_VERSION_LINE=`"$_PENTAHO_JAVA" -version 2>&1 | grep -i "version" | head -1`
JAVA_MAJOR=`echo "$JAVA_VERSION_LINE" | sed -E 's/.*version "([0-9]+)(\.([0-9]+))?.*/\1 \3/' | awk '{ if ($1 == 1) print $2; else print $1 }'`
case "$JAVA_MAJOR" in
	''|*[!0-9]*) JAVA_MAJOR=0 ;;
esac
if [ "$JAVA_MAJOR" -lt 17 ]; then
	echo "Pentaho Data Integration requires Java 17 or newer."
	echo "Found: $JAVA_VERSION_LINE ($_PENTAHO_JAVA)"
	echo "Set PENTAHO_JAVA_HOME to a Java 17 or 21 installation and try again."
	exit 1
fi

# **************************************************
# ** Platform specific libraries ...              **
# **************************************************

LIBPATH="NONE"
STARTUP="$BASEDIR/launcher/launcher.jar"

if [ -z "$IS_YARN" ]; then
	# Go to directory where spoon.sh located
	cd $BASEDIR
else
	cd "$BASEDIR"
fi

case `uname -s` in 
	AIX)
	ARCH=`uname -m`
		case $ARCH in

			ppc)
				LIBPATH=$CURRENTDIR/../libswt/aix/
				;;

			ppc64)
				LIBPATH=$CURRENTDIR/../libswt/aix64/
				;;

			*)
				echo "I'm sorry, this AIX platform [$ARCH] is not yet supported!"
				exit 1
				;;
		esac
		;;
	SunOS)
	ARCH=`uname -m`
		case $ARCH in

			i[3-6]86)
				LIBPATH=$CURRENTDIR/../libswt/solaris-x86/
				;;

			*)
				LIBPATH=$CURRENTDIR/../libswt/solaris/
				;;
		esac
		;;

	Darwin)
    ARCH=`uname -m`
	if [ -z "$IS_KITCHEN" ]; then
		OPT="-XstartOnFirstThread $OPT"
	fi
	case $ARCH in
		x86_64)
			if $($_PENTAHO_JAVA -version 2>&1 | grep "64-Bit" > /dev/null )
                            then
			  LIBPATH=$CURRENTDIR/../libswt/osx64/
                            else
			  LIBPATH=$CURRENTDIR/../libswt/osx/
                            fi
			;;

		arm64)
			# Apple Silicon: native aarch64 SWT
			LIBPATH=$CURRENTDIR/../libswt/osx64_aarch/
			;;

		i[3-6]86)
			LIBPATH=$CURRENTDIR/../libswt/osx/
			;;

		*)
			echo "I'm sorry, this Mac platform [$ARCH] is not yet supported!"
			echo "Please try starting using 'Data Integration 32-bit' or"
			echo "'Data Integration 64-bit' as appropriate."
			exit 1
			;;
	esac
	;;


	Linux)

            if [ -f /sbin/ldconfig ]; then
              LDCONFIG=/sbin/ldconfig
            else
              LDCONFIG=ldconfig
            fi
            HASWEBKITGTK=`$LDCONFIG -p | grep webkitgtk-1.0`
            export LIBWEBKITGTK="$HASWEBKITGTK"
            export JavaScriptCoreUseJIT=0
            if [ -z "$HASWEBKITGTK" ] && [ "1" != "$SKIP_WEBKITGTK_CHECK" ]; then
              echo "#######################################################################"
              echo "WARNING:  no libwebkitgtk-1.0 detected, some features will be unavailable"
              echo "    Consider installing the package with apt-get or yum."
              echo "    e.g. 'sudo apt-get install libwebkitgtk-1.0-0'"
              echo "#######################################################################"
            fi

	    ARCH=`uname -m`
		case $ARCH in
			x86_64)
				if $($_PENTAHO_JAVA -version 2>&1 | grep "64-Bit" > /dev/null )
                                then
				  LIBPATH=$CURRENTDIR/../libswt/linux/x86_64/
                                else
				  LIBPATH=$CURRENTDIR/../libswt/linux/x86/
                                fi
				;;

			i[3-6]86)
				LIBPATH=$CURRENTDIR/../libswt/linux/x86/
				;;

			ppc)
				LIBPATH=$CURRENTDIR/../libswt/linux/ppc/
				;;

			ppc64)
				LIBPATH=$CURRENTDIR/../libswt/linux/ppc64/
				;;

			aarch64|arm64)
				# PDI ships no window library (SWT) for Linux on ARM, so Spoon can't run. Carte, Pan, Kitchen
				# and Import, which come here with -main, open no windows and don't need it.
				if [ "$1" != "-main" ]; then
					echo "I'm sorry, Spoon is not yet supported on this Linux platform [$ARCH]."
					echo "Carte, Pan, Kitchen and Import are."
					exit 1
				fi
				LIBPATH=$CURRENTDIR/../libswt/linux/aarch64/
				;;

			*)
				echo "I'm sorry, this Linux platform [$ARCH] is not yet supported!"
				exit 1
				;;
		esac
		;;

	FreeBSD)
		# note, the SWT library for linux is used, so FreeBSD should have the
		# linux compatibility packages installed
	    ARCH=`uname -m`
		case $ARCH in
			x86_64)
				LIBPATH=$CURRENTDIR/../libswt/linux/x86_64/
				echo "I'm sorry, this FreeBSD platform [$ARCH] is not yet supported!"
				exit 1
				;;

			i[3-6]86)
				LIBPATH=$CURRENTDIR/../libswt/linux/x86/
				;;

			ppc)
				LIBPATH=$CURRENTDIR/../libswt/linux/ppc/
				echo "I'm sorry, this FreeBSD platform [$ARCH] is not yet supported!"
				exit 1
				;;

			*)
				echo "I'm sorry, this FreeBSD platform [$ARCH] is not yet supported!"
				exit 1
				;;
		esac
		;;

	HP-UX)
		LIBPATH=$CURRENTDIR/../libswt/hpux/
		;;
	CYGWIN*)
		./Spoon.bat
		exit
		;;

	*) 
		echo Spoon is not supported on this hosttype : `uname -s`
		exit 1
		;;
esac 

export LIBPATH

# **************************************************
# ** Setup Karaf endorsed libraries directory     **
# **************************************************
JAVA_ENDORSED_DIRS=""
# required for date/time formatting backwards compatibility
JAVA_LOCALE_COMPAT="-Djava.locale.providers=COMPAT,SPI"
# Java 17+ strong encapsulation: packages PDI and its libraries use reflectively
JAVA_ADD_OPENS=""
for p in java.base/java.lang java.base/java.lang.reflect java.base/java.io java.base/java.net \
         java.base/java.nio java.base/java.math java.base/java.security java.base/java.util \
         java.base/sun.nio.ch java.base/sun.net.www.protocol.jar java.base/sun.net.www.protocol.file \
         java.base/sun.net.www.protocol.ftp java.base/sun.net.www.protocol.http \
         java.base/sun.net.www.protocol.https java.base/sun.reflect.misc \
         java.management/javax.management java.management/javax.management.openmbean \
         java.naming/com.sun.jndi.ldap java.security.jgss/sun.security.krb5; do
	JAVA_ADD_OPENS="$JAVA_ADD_OPENS --add-opens=$p=ALL-UNNAMED"
done

# ******************************************************************
# ** Set java runtime options                                     **
# ** Change 2048m to higher values in case you run out of memory  **
# ** or set the PENTAHO_DI_JAVA_OPTIONS environment variable      **
# ******************************************************************

if [ -z "$PENTAHO_DI_JAVA_OPTIONS" ]; then
    PENTAHO_DI_JAVA_OPTIONS="-Xms1024m -Xmx2048m"
fi

OPT="$OPT $PENTAHO_DI_JAVA_OPTIONS -Djava.library.path=$LIBPATH $JAVA_ENDORSED_DIRS $JAVA_LOCALE_COMPAT -DKETTLE_HOME=$KETTLE_HOME -DKETTLE_REPOSITORY=$KETTLE_REPOSITORY -DKETTLE_USER=$KETTLE_USER -DKETTLE_PASSWORD=$KETTLE_PASSWORD -DKETTLE_PLUGIN_PACKAGES=$KETTLE_PLUGIN_PACKAGES -DKETTLE_LOG_SIZE_LIMIT=$KETTLE_LOG_SIZE_LIMIT -DKETTLE_JNDI_ROOT=$KETTLE_JNDI_ROOT"

# optional line for attaching a debugger
# OPT="$OPT -Xdebug -Xnoagent -Djava.compiler=NONE -Xrunjdwp:transport=dt_socket,server=y,suspend=n,address=5005"

# ***************
# ** Run...    **
# ***************
inputtoexitstatus() {
  read exitstatus
  return $exitstatus
}

# carte.sh asks for this: Java replaces this script, so it gets the signals sent to it (SIGTERM from "docker stop") and its
# exit code is the script's. Nothing below runs then. FILTER_GTK_WARNINGS needs Java as a child and doesn't apply.
# kitchen.sh and pan.sh don't use it, and setting it for them changes nothing: they wait for this script as their child.
# To run Kitchen or Pan as the main process of a container, start this script directly:
#   PENTAHO_DI_EXEC_JAVA=Y ./spoon.sh -main org.pentaho.di.kitchen.Kitchen -initialDir "$(pwd)/" -file=...
if [ "${PENTAHO_DI_EXEC_JAVA}" = "Y" ] ; then
    unset PENTAHO_DI_EXEC_JAVA # not for the scripts that a job starts
    exec "$_PENTAHO_JAVA"  $JAVA_ADD_OPENS $OPT -jar "$STARTUP" -lib $LIBPATH "${1+$@}"
fi

if [ -n "${FILTER_GTK_WARNINGS}" ] ; then
    (((("$_PENTAHO_JAVA"  $JAVA_ADD_OPENS $OPT -jar "$STARTUP" -lib $LIBPATH "${1+$@}"  2>&1; echo $? >&3 ) | grep -viE "Gtk-WARNING|GLib-GObject|GLib-CRITICAL|^$" >&4 ) 3>&1)| inputtoexitstatus ) 4>&1
else
    "$_PENTAHO_JAVA"  $JAVA_ADD_OPENS $OPT -jar "$STARTUP" -lib $LIBPATH "${1+$@}"
fi
EXIT_CODE=$?

# return to the catalog from which spoon.sh has been started
cd "$INITIALDIR"

exit $EXIT_CODE
