@echo off
rem Usage: lockscreen-3gs.bat on     point the lock-screen camera button at 3GS, once
rem        lockscreen-3gs.bat stick  also let 3GS put it back after every reboot
rem        lockscreen-3gs.bat off    stop that and put the Xiaomi camera back
set ADB=C:\Users\Emil\android-sdk\platform-tools\adb.exe
if /i "%1"=="stick" "%ADB%" shell pm grant com.emilgigov.threegs android.permission.WRITE_SECURE_SETTINGS
if /i "%1"=="off" "%ADB%" shell pm revoke com.emilgigov.threegs android.permission.WRITE_SECURE_SETTINGS
"%ADB%" push "%~dp0lockscreen-3gs.sh" /data/local/tmp/lockscreen-3gs.sh >nul
"%ADB%" shell sh /data/local/tmp/lockscreen-3gs.sh %1
