@echo off
rem AiCompanion/build.bat -- Windows double-click wrapper for build.sh
rem All arguments are forwarded to build.sh, e.g.:
rem   build.bat                 default: all-plugin + all-plugin-no-llm + all-plugin-no-onnx
rem   build.bat --all-plugin    deprecated alias of default (all built-in plugins already included)
rem   build.bat --gate          run CI gate first
rem Run `sh build.sh --help` for the full option list.
setlocal
rem Enable repo git hooks (.githooks); silent when git or repo is unavailable.
git config core.hooksPath .githooks >nul 2>nul
set "ROOT=%~dp0"
set "SH=%ROOT:\=/%build.sh"

if defined BASH (
  "%BASH%" "%SH%" %*
  exit /b %ERRORLEVEL%
)

for %%B in (
  "C:\Program Files\Git\bin\bash.exe"
  "C:\Program Files\Git\usr\bin\bash.exe"
  "C:\Program Files (x86)\Git\bin\bash.exe"
  "C:\msys64\usr\bin\bash.exe"
) do (
  if exist %%~B (
    "%%~B" "%SH%" %*
    exit /b %ERRORLEVEL%
  )
)

where bash >nul 2>nul
if %ERRORLEVEL% EQU 0 (
  bash "%SH%" %*
  exit /b %ERRORLEVEL%
)

echo [build] bash not found. Install Git Bash / MSYS2 or run build.sh in Git Bash.
exit /b 2
