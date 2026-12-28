#!/bin/sh
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
# Stops and removes the helix-worker service. Keeps the package, its work/ and logs/ folders and the helix-worker user;
# remove those by hand if you want them gone (userdel helix-worker).

set -e
[ "$(id -u)" = 0 ] || { echo "uninstall-service: run it as root (sudo)" >&2; exit 1; }
systemctl disable --now helix-worker.service 2> /dev/null || true
rm -f /etc/systemd/system/helix-worker.service
systemctl daemon-reload
echo "The helix-worker service is removed."
