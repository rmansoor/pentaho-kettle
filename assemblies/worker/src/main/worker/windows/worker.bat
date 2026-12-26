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
REM Starts a Helix worker: Carte with the Tray plugin, using worker.properties next to this script. Runs in the
REM foreground; the helix-worker service (helix-worker.exe, WinSW) starts it again when it stops, also after
REM running out of memory (-XX:+ExitOnOutOfMemoryError).

setlocal DisableDelayedExpansion
set "DIR=%~dp0"
set "DIR=%DIR:~0,-1%"
set "PROPS=%DIR%\worker.properties"
if defined HELIX_WORKER_PROPERTIES set "PROPS=%HELIX_WORKER_PROPERTIES%"

REM The package path ends up on Java's command line: no quote, percent, exclamation mark, caret, ampersand,
REM pipe or angle brackets in it.
echo(%DIR%| findstr /L /C:"%%" /C:"!" /C:"^" /C:"&" /C:"|" /C:"<" /C:">" >nul && goto badDir
echo(%DIR%| findstr /L /C:^" >nul && goto badDir

REM Read worker.properties: key = value, # comments; the last value wins.
for %%k in (tray.url tray.token tray.token.file worker.id bind port advertised.url slots labels heap) do set "P_%%k="
if exist "%PROPS%" (
  for /f "usebackq eol=# tokens=1,* delims==" %%a in ("%PROPS%") do call :prop "%%a" "%%b"
)

if not defined TRAY_URL set "TRAY_URL=%P_tray.url%"
if not defined TRAY_URL call :fail "set tray.url in %PROPS%" & exit /b 1
echo(%TRAY_URL%| findstr /R /B /C:"https*://." >nul || (call :fail "tray.url must start with http:// or https://" & exit /b 1)

if defined TRAY_TOKEN goto haveToken
set "TOKEN_FILE=%P_tray.token.file%"
if not defined TOKEN_FILE if exist "%DIR%\work\tray.token" set "TOKEN_FILE=%DIR%\work\tray.token"
if defined TOKEN_FILE (
  if not exist "%TOKEN_FILE%" (call :fail "can't read tray.token.file %TOKEN_FILE%" & exit /b 1)
  set /p TRAY_TOKEN=<"%TOKEN_FILE%"
  call :warnIfShared "%TOKEN_FILE%" "the token file %TOKEN_FILE% can be read by all users; keep it readable by the service account only"
) else (
  set "TRAY_TOKEN=%P_tray.token%"
  if defined P_tray.token call :warnIfShared "%PROPS%" "the registration token is in %PROPS%, which is readable by others; move it to a token file (tray.token.file)"
)
:haveToken
if not defined TRAY_TOKEN call :fail "no registration token: run install-service.bat, set TRAY_TOKEN, or set tray.token.file in %PROPS%" & exit /b 1

if not defined TRAY_WORKER_ID set "TRAY_WORKER_ID=%P_worker.id%"
if not defined TRAY_WORKER_ID set "TRAY_WORKER_ID=%COMPUTERNAME%"
echo(%TRAY_WORKER_ID%| findstr /R /X /C:"[A-Za-z0-9][A-Za-z0-9._-]*" >nul || (call :fail "worker.id may have letters, digits, dot, dash and underscore only" & exit /b 1)

set "BIND=%P_bind%"
if not defined BIND set "BIND=0.0.0.0"
echo(%BIND%| findstr /R /X /C:"[A-Za-z0-9.:_-]*" >nul || (call :fail "bind must be an address or a host name" & exit /b 1)
set "PORT=%P_port%"
if not defined PORT set "PORT=8081"
echo(%PORT%| findstr /R /X /C:"[1-9][0-9]*" >nul || (call :fail "port must be a number from 1 to 65535" & exit /b 1)
if %PORT% GTR 65535 call :fail "port must be a number from 1 to 65535" & exit /b 1

if not defined TRAY_ADVERTISED_URL set "TRAY_ADVERTISED_URL=%P_advertised.url%"
if not defined TRAY_ADVERTISED_URL set "TRAY_ADVERTISED_URL=http://%COMPUTERNAME%:%PORT%"

if defined P_slots (
  echo(%P_slots%| findstr /R /X /C:"[1-9][0-9]*" >nul || (call :fail "slots must be a whole number above 0" & exit /b 1)
  set "TRAY_SLOTS=%P_slots%"
)
if defined P_labels set "TRAY_LABELS=%P_labels%"

set "HEAP=%P_heap%"
if not defined HEAP set "HEAP=70%%"
echo(%HEAP%| findstr /R /X /C:"[1-9][0-9]%%" >nul && goto heapShare
echo(%HEAP%| findstr /R /X /I /C:"[1-9][0-9]*[mg]" >nul || (call :fail "heap must be a share such as 70%% or a size such as 12g" & exit /b 1)
set "HEAP_OPT=-Xmx%HEAP%"
goto heapDone
:heapShare
set "PCT=%HEAP:~0,-1%"
if %PCT% LSS 10 call :fail "heap as a share must be from 10%% to 90%%" & exit /b 1
if %PCT% GTR 90 call :fail "heap as a share must be from 10%% to 90%%" & exit /b 1
set "HEAP_OPT=-XX:MaxRAMPercentage=%PCT%"
:heapDone

set "KETTLE_HOME=%DIR%\work"
if not exist "%KETTLE_HOME%\.kettle" mkdir "%KETTLE_HOME%\.kettle" || (call :fail "can't write to %KETTLE_HOME%" & exit /b 1)
if not exist "%KETTLE_HOME%\tmp" mkdir "%KETTLE_HOME%\tmp"

REM Carte's own login (for its pages, not for Tray, which signs its calls): a random one, never the stock one.
if not exist "%KETTLE_HOME%\.kettle\kettle.pwd" (
  powershell -NoProfile -NonInteractive -Command "$b=New-Object byte[] 24; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); $p=([Convert]::ToBase64String($b)) -replace '[^A-Za-z0-9]',''; [IO.File]::WriteAllText($env:KETTLE_HOME+'\.kettle\kettle.pwd', 'worker: '+$p+[char]10)" || (call :fail "can't write the Carte login" & exit /b 1)
)

REM Out of memory: the JVM exits, so the service starts a clean one; Carte.bat adds the marker the Tray plugin
REM reports when the worker is back (CWDI-451).
set "PENTAHO_DI_JAVA_OPTIONS=%HEAP_OPT% -XX:+ExitOnOutOfMemoryError "-Djava.io.tmpdir=%KETTLE_HOME%\tmp" %PENTAHO_DI_JAVA_OPTIONS%"
set "TRAY_ENABLED=true"

cd /d "%DIR%\data-integration"
call "%DIR%\data-integration\Carte.bat" %BIND% %PORT%
exit /b %ERRORLEVEL%

:prop
REM %1 = key with spaces around it, %2 = value with spaces around it
set "K=%~1"
set "V=%~2"
for /f "tokens=* delims= " %%x in ("%K%") do set "K=%%x"
:propTrimK
if "%K:~-1%"==" " set "K=%K:~0,-1%" & goto propTrimK
if defined V for /f "tokens=* delims= " %%x in ("%V%") do set "V=%%x"
:propTrimV
if defined V if "%V:~-1%"==" " set "V=%V:~0,-1%" & goto propTrimV
set "P_%K%=%V%"
exit /b 0

:warnIfShared
icacls "%~1" 2>nul | findstr /I /C:"Everyone:" /C:"BUILTIN\Users:" /C:"Authenticated Users:" >nul && echo helix-worker: %~2 1>&2
exit /b 0

:fail
echo helix-worker: %~1 1>&2
exit /b 1

:badDir
echo helix-worker: the package folder's path has a quote or one of %% ! ^^ ^& ^| ^< ^> in it; move it 1>&2
exit /b 1
