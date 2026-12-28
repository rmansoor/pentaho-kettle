@echo off
REM SPDX-FileCopyrightText: 2026 CrossWalk Data
REM SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
REM Stops and removes the helix-worker service. Keeps the package and its work\ and logs\ folders.
REM Run it from an administrator command prompt.
net session >nul 2>&1 || (echo uninstall-service: run it from an administrator command prompt 1>&2 & exit /b 1)
"%~dp0helix-worker.exe" stop
"%~dp0helix-worker.exe" uninstall || exit /b 1
echo The helix-worker service is removed.
