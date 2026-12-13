@echo off
rem Copies Claude's edited sources back, runs the unit tests, builds the
rem debug APK and installs it over the existing app on the USB-connected phone.
rem Output is also written to husky701-dash\_app_src\deploy.log.
setlocal
set REPO=%~dp0..\..
set LOG=%REPO%\_app_src\deploy.log
set JAVA_HOME=%USERPROFILE%\Android\jdk-17
set ADB=%USERPROFILE%\Android\sdk\platform-tools\adb.exe
set APK=%USERPROFILE%\Android\build\Husky701.Android\app\outputs\apk\debug\app-debug.apk

echo [1/3] Copying edited sources back... > "%LOG%"
robocopy "%REPO%\_app_src" "%REPO%\android\app\src\main\java\com\husky701\dash" *.kt /NJH /NJS /NDL >> "%LOG%"

echo [2/3] Tests + build (a minute or two)...
echo [2/3] Tests + build >> "%LOG%"
pushd "%REPO%\android"
call gradlew.bat testDebugUnitTest assembleDebug >> "%LOG%" 2>&1
set BUILD=%ERRORLEVEL%
popd
if not "%BUILD%"=="0" (
  echo BUILD FAILED - see %LOG%
  echo BUILD FAILED >> "%LOG%"
  pause
  exit /b 1
)

echo [3/3] Installing on the phone...
echo [3/3] Install >> "%LOG%"
"%ADB%" install -r "%APK%" >> "%LOG%" 2>&1
if errorlevel 1 (
  echo INSTALL FAILED - is the phone connected with USB debugging on? See %LOG%
  echo INSTALL FAILED >> "%LOG%"
) else (
  "%ADB%" shell am start -n com.husky701.dash/.MainActivity >> "%LOG%" 2>&1
  echo DONE - app updated on the phone.
  echo DONE >> "%LOG%"
)
pause
