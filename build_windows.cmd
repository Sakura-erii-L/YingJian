@echo off
setlocal
cd /d "%~dp0"
if not defined ANDROID_HOME if exist "%LOCALAPPDATA%\Android\Sdk" set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
if not defined JAVA_HOME if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\javac.exe" set "JAVA_HOME=%ProgramFiles%\Android\Android Studio\jbr"
where py >nul 2>&1
if errorlevel 1 (
  python build_sdk.py %*
) else (
  py -3 build_sdk.py %*
)
if errorlevel 1 goto failed
echo Build or tests completed.
pause
exit /b 0
:failed
echo Failed. Check the log above and README.md.
pause
exit /b 1
