@echo off
REM SPDX-FileCopyrightText: 2026 CrossWalk Data
REM SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary

REM pdi-plugins: the Plugin Manager command line for this installation (CWDI-360); see pdi-plugins.sh.
REM helix-plugins-cli and helix-plugin-core (version ${helix-plugin-core.version}) are in lib\.
setlocal
set "DIR=%~dp0"
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java"
echo %* | findstr /C:"--pdi " >nul
if %ERRORLEVEL%==0 (
  "%JAVA%" -cp "%DIR%lib\*" org.pentaho.helix.plugins.cli.Main %*
) else (
  "%JAVA%" -cp "%DIR%lib\*" org.pentaho.helix.plugins.cli.Main --pdi "%DIR%plugins" %*
)
exit /b %ERRORLEVEL%
