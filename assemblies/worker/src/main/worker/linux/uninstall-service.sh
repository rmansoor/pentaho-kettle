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
# Stops and removes the helix-worker service. Keeps the package, its work/ and logs/ folders and the helix-worker user;
# remove those by hand if you want them gone (userdel helix-worker).

set -e
[ "$(id -u)" = 0 ] || { echo "uninstall-service: run it as root (sudo)" >&2; exit 1; }
systemctl disable --now helix-worker.service 2> /dev/null || true
rm -f /etc/systemd/system/helix-worker.service
systemctl daemon-reload
echo "The helix-worker service is removed."
