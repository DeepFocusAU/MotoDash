@echo off
rem Runs the unit tests, builds the
rem debug APK and installs it over the existing app on the USB-connected phone.
rem Output is also written to %USERPROFILE%\Android\build\deploy.log (outside the repo).
setlocal
set REPO=%~dp0..\..
set LOG=%USERPROFILE%\Android\build\deploy.log
set JAVA_HOME=%USERPROFILE%\Android\jdk-17
set ADB=%USERPROFILE%\Android\sdk\platform-tools\adb.exe
set APK=%USERPROFILE%\Android\build\Husky701.Android\app\outputs\apk\debug\app-debug.apk

echo [1/3] Building from android\app\src > "%LOG%"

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

echo [3/3] Backing up the dash's saved data (fuel, trip, settings), then installing...
rem The debug build lets run-as read the app's own files. The last good copy is kept in
rem %USERPROFILE%\Android\build\backup (dashdata.xml = fuel and trip), the one before as .prev.
set BK=%USERPROFILE%\Android\build\backup
if not exist "%BK%" mkdir "%BK%"
for %%F in (dashdata dash) do (
  "%ADB%" exec-out run-as com.husky701.dash cat shared_prefs/%%F.xml > "%BK%\%%F.xml.new" 2>nul
  rem keep it only if it really is the app's data (an error message must not replace a good backup)
  findstr /c:"<map" "%BK%\%%F.xml.new" >nul && (
    if exist "%BK%\%%F.xml" move /y "%BK%\%%F.xml" "%BK%\%%F.prev.xml" >nul
    move /y "%BK%\%%F.xml.new" "%BK%\%%F.xml" >nul
    echo   backed up %%F.xml
  ) || del "%BK%\%%F.xml.new" 2>nul
)
echo [3/3] Install >> "%LOG%"
"%ADB%" install -r "%APK%" >> "%LOG%" 2>&1
if errorlevel 1 (
  echo INSTALL FAILED - is the phone connected with USB debugging on? See %LOG%
  findstr /c:"INSTALL_FAILED_UPDATE_INCOMPATIBLE" "%LOG%" >nul && (
    echo.
    echo   The app on the phone was signed by a different build machine.
    echo   DO NOT UNINSTALL IT: that deletes the fuel and trip data. Tell Claude instead.
  )
  echo INSTALL FAILED >> "%LOG%"
) else (
  "%ADB%" shell am start -n com.husky701.dash/.MainActivity >> "%LOG%" 2>&1
  echo DONE - app updated on the phone.
  echo DONE >> "%LOG%"
)
pause
