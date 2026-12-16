@echo off
rem One-time setup on the Dumber Mini: lets the Symbian launcher add the other phone's texts and calls.
rem Connect the Dumber with USB (USB debugging on), then double-click this file.
set ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
if not exist "%ADB%" set ADB=adb
set PKG=no.kianosh.symbianlauncher
echo Waiting for the phone...
"%ADB%" wait-for-device
"%ADB%" shell pm grant %PKG% android.permission.WRITE_CALL_LOG
"%ADB%" shell pm grant %PKG% android.permission.READ_CALL_LOG
"%ADB%" shell pm grant %PKG% android.permission.WRITE_SMS 2>nul
"%ADB%" shell appops set %PKG% WRITE_SMS allow
"%ADB%" shell appops get %PKG% WRITE_SMS
echo.
echo Done. If the line above says "WRITE_SMS: allow", texts will sync.
pause
