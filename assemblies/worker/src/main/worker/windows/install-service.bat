@echo off
REM ******************************************************************************
REM
REM Pentaho
REM
REM Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
REM
REM Use of this software is governed by the Business Source License included
REM in the LICENSE.TXT file.
REM
REM Change Date: 2030-06-15
REM ******************************************************************************
REM
REM Installs the Helix worker in this folder as the Windows service helix-worker, run as its own virtual account
REM NT SERVICE\helix-worker. Run it from an administrator command prompt:  install-service.bat [token-file]
REM The registration token comes from the file given, from TRAY_TOKEN, or is asked for, and is kept in
REM work\tray.token, readable by the service account and administrators only.

setlocal DisableDelayedExpansion
set "DIR=%~dp0"
set "DIR=%DIR:~0,-1%"
set "ACCOUNT=NT SERVICE\helix-worker"

net session >nul 2>&1 || (echo install-service: run it from an administrator command prompt 1>&2 & exit /b 1)
findstr /R /B /C:" *tray\.url *= *https*://." "%DIR%\worker.properties" >nul || (echo install-service: set tray.url in %DIR%\worker.properties first 1>&2 & exit /b 1)

if not exist "%DIR%\work" mkdir "%DIR%\work"
if not exist "%DIR%\logs" mkdir "%DIR%\logs"

set "TOKEN="
if not "%~1"=="" (
  if not exist "%~1" (echo install-service: can't read %~1 1>&2 & exit /b 1)
  set /p TOKEN=<"%~1"
) else if defined TRAY_TOKEN (
  set "TOKEN=%TRAY_TOKEN%"
) else if not exist "%DIR%\work\tray.token" (
  for /f "usebackq delims=" %%t in (`powershell -NoProfile -Command "$s=Read-Host 'Registration token (from the Tray administrator)' -AsSecureString; [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))"`) do set "TOKEN=%%t"
  if not defined TOKEN (echo install-service: no token given 1>&2 & exit /b 1)
)
if defined TOKEN (
  >"%DIR%\work\tray.token" echo(%TOKEN%
)
set "TOKEN="

"%DIR%\helix-worker.exe" install || exit /b 1

REM The package is read-only for the service; it writes only to work\ and logs\. The token file is for the
REM service account and administrators only.
icacls "%DIR%" /grant:r "%ACCOUNT%:(OI)(CI)RX" /T /Q >nul
icacls "%DIR%\work" /grant:r "%ACCOUNT%:(OI)(CI)M" /T /Q >nul
icacls "%DIR%\logs" /grant:r "%ACCOUNT%:(OI)(CI)M" /T /Q >nul
icacls "%DIR%\worker.properties" /inheritance:r /grant:r "Administrators:F" "SYSTEM:F" "%ACCOUNT%:R" /Q >nul
if exist "%DIR%\work\tray.token" icacls "%DIR%\work\tray.token" /inheritance:r /grant:r "Administrators:F" "SYSTEM:F" "%ACCOUNT%:R" /Q >nul

"%DIR%\helix-worker.exe" start || exit /b 1
echo Installed and started. Its log: %DIR%\logs
echo It appears on the Tray page as Pending until an administrator approves it.
