@echo off
rem Puts this PC on GitHub's main (consolidated in PR #5), which already contains
rem everything this PC had: the node-fw-1.9 commits and the edits made on 13 Dec.
rem Safe: those edits are kept in a git stash first, and untracked files (map PDFs,
rem ride logs, _app_src) are not touched.
setlocal
cd /d "%~dp0"
echo Current branch and changes:
git status --short --branch
echo.
echo [1/3] Keeping today's edits in a stash (they are already in the consolidated branch)...
git stash push -m "13 Dec edits, already in main" -- android || goto :fail
rem the new files are tracked on the consolidated branch; remove the identical local copies
del /q "android\app\src\main\java\com\husky701\dash\SpeedLimit.kt" 2>nul
del /q "android\app\src\main\java\com\husky701\dash\RouteGuide.kt" 2>nul
del /q "android\app\src\test\java\com\husky701\dash\SpeedLimitTest.kt" 2>nul
del /q "android\app\src\test\java\com\husky701\dash\RouteGuideTest.kt" 2>nul
echo [2/3] Fetching from GitHub...
git fetch origin || goto :fail
echo [3/3] Switching to main...
git switch -C main --track origin/main || goto :fail
echo.
git log --oneline -5
echo.
echo DONE. This PC is on the consolidated code. Run android\tools\deploy-app.bat to put it on the phone.
echo From now on, git pull before working and git push after, so nothing drifts again.
pause
exit /b 0
:fail
echo.
echo Something went wrong - nothing was lost (see git stash list). Tell Claude what it says above.
pause
exit /b 1
