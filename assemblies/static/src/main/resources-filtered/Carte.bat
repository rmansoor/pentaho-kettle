@echo off

REM *****************************************************************************
REM
REM Pentaho Data Integration
REM
REM Copyright (C) 2006 - ${copyright.year} by Hitachi Vantara : http://www.hitachivantara.com
REM
REM *****************************************************************************
REM
REM Licensed under the Apache License, Version 2.0 (the "License");
REM you may not use this file except in compliance with
REM the License. You may obtain a copy of the License at
REM
REM    http://www.apache.org/licenses/LICENSE-2.0
REM
REM Unless required by applicable law or agreed to in writing, software
REM distributed under the License is distributed on an "AS IS" BASIS,
REM WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
REM See the License for the specific language governing permissions and
REM limitations under the License.
REM
REM *****************************************************************************

setlocal
pushd %~dp0

SET OPT=%OPT% "-Dorg.mortbay.util.URI.charset=UTF-8"
SET STARTTITLE="Carte"
SET SPOON_CONSOLE=1
REM ***********************************************************************
REM ** Optionally set up the options for JAAS (uncomment to make active) **
REM ***********************************************************************

REM set OPT=%OPT% -Djava.security.auth.login.config=%JAAS_LOGIN_MODULE_CONFIG%
REM set OPT=%OPT% -Dloginmodulename=%JAAS_LOGIN_MODULE_NAME%
REM When the worker runs out of memory, leave a marker: the Tray plugin reports it when the worker starts again,
REM so the runs Tray lost say why. Set TRAY_OOM_MARKER to put it elsewhere. Skipped when OPT or
REM PENTAHO_DI_JAVA_OPTIONS already sets -XX:OnOutOfMemoryError, and, with a warning, for a path with a quote,
REM percent sign, exclamation mark, caret, ampersand, pipe or angle bracket in it, which would break this command
REM line or run part of it.
echo "%OPT% %PENTAHO_DI_JAVA_OPTIONS%" | findstr /C:"OnOutOfMemoryError=" >nul && goto trayOomDone
set "TRAY_OOM_FROM=TRAY_OOM_MARKER"
if not defined TRAY_OOM_MARKER if defined KETTLE_HOME set "TRAY_OOM_FROM=KETTLE_HOME"
if not defined TRAY_OOM_MARKER if not defined KETTLE_HOME set "TRAY_OOM_FROM=USERPROFILE"
call :trayOomUnsafe %TRAY_OOM_FROM% && goto trayOomUnsafePath
if "%TRAY_OOM_FROM%"=="KETTLE_HOME" set "TRAY_OOM_MARKER=%KETTLE_HOME%\.kettle\tray-worker.oom"
if "%TRAY_OOM_FROM%"=="USERPROFILE" set "TRAY_OOM_MARKER=%USERPROFILE%\.kettle\tray-worker.oom"
SET "OPT=%OPT% "-XX:OnOutOfMemoryError=cmd /c type nul > \"%TRAY_OOM_MARKER%\"" "-Dtray.oom.marker=%TRAY_OOM_MARKER%""
goto trayOomDone
:trayOomUnsafePath
echo Tray: no out-of-memory marker, as the path from %TRAY_OOM_FROM% has a quote or one of %% ! ^^ ^& ^| ^< ^> in it; set TRAY_OOM_MARKER to another path 1>&2
goto trayOomDone
REM Whether the variable named by the first argument holds such a character. It is read through the output of
REM SET, which cmd doesn't parse.
:trayOomUnsafe
set %1 2>nul | findstr /I /B /L /C:"%1=" | findstr /L /C:"%%" /C:"!" /C:"^" /C:"&" /C:"|" /C:"<" /C:">" >nul && exit /b 0
set %1 2>nul | findstr /I /B /L /C:"%1=" | >nul findstr /L /C:\"
if errorlevel 1 exit /b 1
exit /b 0
:trayOomDone
call Spoon.bat -main org.pentaho.di.www.Carte %*
popd
