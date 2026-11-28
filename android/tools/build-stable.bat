@echo off
rem Double-click launcher for build-stable.ps1 (tests -> release APK -> KSP check -> verify -> archive).
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-stable.ps1" %*
set "rc=%errorlevel%"
if not "%rc%"=="0" (
  echo.
  echo Build failed with exit code %rc%. See the output above.
) else (
  echo.
  echo Build finished.
)
pause
exit /b %rc%
