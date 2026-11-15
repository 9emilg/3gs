#!/system/bin/sh
# Points the HyperOS lock-screen camera button at 3GS ("on") or back at the Xiaomi camera ("off").
# Icon and name stay the camera's, because the shortcut loads them from packageName.
#
# isOverlay is what makes it last. When the lock screen starts (every boot), it rebuilds any shortcut
# that is not marked as an overlay from the app named in packageName, which puts the Xiaomi camera
# back as the target. An overlay entry is used exactly as stored.
if [ "$1" = "off" ]; then
  target='"targetClass":"com.android.camera.Camera","targetPackage":"com.android.camera"'
  overlay=false
else
  target='"targetClass":"com.emilgigov.threegs.MainActivity","targetPackage":"com.emilgigov.threegs"'
  overlay=true
fi
settings put secure keyguard_shortcut_right "{\"action\":\"android.media.action.STILL_IMAGE_CAMERA\",\"iconId\":\"@2131232978\",\"isOverlay\":$overlay,\"isSystemDefault\":false,\"nameId\":\"@2132019981\",\"packageName\":\"com.android.camera\",\"tag\":\"CAMERA_CAPTURE\",$target}"
settings get secure keyguard_shortcut_right
