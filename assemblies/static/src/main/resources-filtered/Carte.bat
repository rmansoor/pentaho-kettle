@echo off
REM ******************************************************************************
REM
REM Pentaho
REM
REM Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
REM
REM Use of this software is governed by the Business Source License included
REM in the LICENSE.TXT file.
REM
REM Change Date: 2030-06-15
REM ******************************************************************************
setlocal
pushd "%~dp0"

SET "OPT=%OPT% -Dorg.mortbay.util.URI.charset=UTF-8"
SET "STARTTITLE=Carte"
SET "SPOON_CONSOLE=1"
REM ***********************************************************************
REM ** Optionally set up the options for JAAS (uncomment to make active) **
REM ***********************************************************************

REM set OPT=%OPT% -Djava.security.auth.login.config=%JAAS_LOGIN_MODULE_CONFIG%
REM set OPT=%OPT% -Dloginmodulename=%JAAS_LOGIN_MODULE_NAME%
REM When the worker runs out of memory, leave a marker: the Tray plugin reports it when the worker starts again,
REM so the runs Tray lost say why. Set TRAY_OOM_MARKER to put it elsewhere. Skipped when OPT or
REM PENTAHO_DI_JAVA_OPTIONS already sets -XX:OnOutOfMemoryError.
echo "%OPT% %PENTAHO_DI_JAVA_OPTIONS%" | findstr /C:"OnOutOfMemoryError=" >nul && goto trayOomDone
if not defined TRAY_OOM_MARKER if defined KETTLE_HOME set "TRAY_OOM_MARKER=%KETTLE_HOME%\.kettle\tray-worker.oom"
if not defined TRAY_OOM_MARKER set "TRAY_OOM_MARKER=%USERPROFILE%\.kettle\tray-worker.oom"
SET "OPT=%OPT% "-XX:OnOutOfMemoryError=cmd /c type nul > \"%TRAY_OOM_MARKER%\"" "-Dtray.oom.marker=%TRAY_OOM_MARKER%""
:trayOomDone
call Spoon.bat -main org.pentaho.di.www.Carte %*
popd
