#!/system/bin/sh
# Points the HyperOS lock-screen camera button at 3GS ("on") or back at the Xiaomi camera ("off").
# Icon and name stay the camera's, because the shortcut loads them from packageName.
if [ "$1" = "off" ]; then
  target='"targetClass":"com.android.camera.Camera","targetPackage":"com.android.camera"'
else
  target='"targetClass":"com.emilgigov.threegs.MainActivity","targetPackage":"com.emilgigov.threegs"'
fi
settings put secure keyguard_shortcut_right "{\"action\":\"android.media.action.STILL_IMAGE_CAMERA\",\"iconId\":\"@2131232978\",\"isOverlay\":false,\"isSystemDefault\":false,\"nameId\":\"@2132019981\",\"packageName\":\"com.android.camera\",\"tag\":\"CAMERA_CAPTURE\",$target}"
settings get secure keyguard_shortcut_right
