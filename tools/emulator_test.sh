#!/bin/bash
# エミュレーターでアプリを操作し、画面を shots/ に保存する
P=com.ttounai.realtime3d
mkdir -p shots
adb install -r app/build/outputs/apk/debug/app-debug.apk || exit 1
adb logcat -c
shot() { adb exec-out screencap -p > shots/$1.png; }
tap() {
  adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1
  xy=$(adb shell cat /sdcard/u.xml | grep -o "text=\"$1[^\"]*\"[^>]*bounds=\"[^\"]*\"" | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
  echo "tap $1 -> $xy"
  [ -n "$xy" ] && adb shell input tap $xy; sleep 3
}
photo() {
  adb shell am force-stop $P
  adb push $1 /data/local/tmp/test.jpg; adb shell chmod 644 /data/local/tmp/test.jpg
  adb shell run-as $P mkdir -p files; adb shell run-as $P cp /data/local/tmp/test.jpg files/test.jpg
  adb shell am start -n $P/.MainActivity; sleep $2
}
photo photo1.jpg 40
shot 1_start; tap "表示"; shot 2_lines; tap "表示"; shot 3_outline; tap "視点"; shot 4_outline_front
tap "表示"; shot 5_surface_front; tap "色"; shot 6_camera_front; tap "視点"; shot 7_camera_oblique
photo photo2.jpg 20
shot 8_photo2; tap "視点"; tap "表示"; shot 9_photo2_lines_front
adb shell run-as $P rm files/test.jpg; adb shell am force-stop $P
adb shell pm grant $P android.permission.CAMERA
adb shell am start -n $P/.MainActivity; sleep 25; shot 10_emucamera
adb shell settings put system accelerometer_rotation 0; adb shell settings put system user_rotation 1; sleep 8; shot 11_landscape
adb logcat -d | grep -E "realtime3D|AndroidRuntime|FATAL|onnxruntime|CameraX" | tail -150 > shots/log.txt
exit 0
