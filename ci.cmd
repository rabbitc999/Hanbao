@echo off
rem AiCompanion/ci.cmd -- Windows double-click / cmd wrapper for ci.ps1
setlocal
rem Enable repo git hooks (.githooks); silent when git or repo is unavailable.
git config core.hooksPath .githooks >nul 2>nul
set "PS1=%~dp0ci.ps1"
powershell -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %*
exit /b %ERRORLEVEL%
