#!/system/bin/sh
# Points the HyperOS lock-screen camera button at 3GS ("on") or back at the Xiaomi camera ("off").
# Icon and name stay the camera's, because the shortcut loads them from packageName.
#
# This does not survive a reboot by itself: when the lock screen starts it rebuilds the shortcut from
# the app named in packageName, which puts the Xiaomi camera back. Marking the entry as an overlay
# does not help either, because overlays are checked against a registry only system apps can write.
# So 3GS sets it again after every boot, which needs "stick" (see the .bat) and Autostart allowed.
if [ "$1" = "off" ]; then
  target='"targetClass":"com.android.camera.Camera","targetPackage":"com.android.camera"'
else
  target='"targetClass":"com.emilgigov.threegs.MainActivity","targetPackage":"com.emilgigov.threegs"'
fi
settings put secure keyguard_shortcut_right "{\"action\":\"android.media.action.STILL_IMAGE_CAMERA\",\"iconId\":\"@2131232978\",\"isOverlay\":false,\"isSystemDefault\":false,\"nameId\":\"@2132019981\",\"packageName\":\"com.android.camera\",\"tag\":\"CAMERA_CAPTURE\",$target}"
settings get secure keyguard_shortcut_right
