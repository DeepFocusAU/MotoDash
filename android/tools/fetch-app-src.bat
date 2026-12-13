@echo off
rem Copies the Android app's Kotlin sources up to husky701-dash\_app_src
rem so Claude can read and edit them (the real folder is nested too deep).
setlocal
set REPO=%~dp0..\..
robocopy "%REPO%\android\app\src\main\java\com\husky701\dash" "%REPO%\_app_src" *.kt /NJH /NJS /NFL /NDL
echo.
echo Sources copied to %REPO%\_app_src - tell Claude "go".
pause
