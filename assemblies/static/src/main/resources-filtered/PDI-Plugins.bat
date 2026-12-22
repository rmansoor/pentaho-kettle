@echo off
REM *****************************************************************************
REM
REM Pentaho Data Integration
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
