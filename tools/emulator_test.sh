#!/bin/bash
# エミュレーターでアプリを操作し、画面を shots/ に保存する
P=com.ttounai.realtime3d
mkdir -p shots
adb install -r app/build/outputs/apk/debug/app-debug.apk || exit 1
adb logcat -c
adb shell settings put secure immersive_mode_confirmations confirmed
shot() { adb exec-out screencap -p > shots/$1.png; }
# 映像が常に動いていて画面部品を探せないため、pixel_6での座標を直接押す
tap() {
  case $1 in
    表示) xy="190 1713" ;;
    色) xy="540 1713" ;;
    視点) xy="190 1847" ;;
  esac
  adb shell input tap $xy; sleep 3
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
adb shell input tap 1000 300; sleep 3; shot 12_landscape_full
adb shell settings put system user_rotation 0; sleep 4
# 計算で作った机を、合成後の画面で開く
adb root; sleep 3
adb push app/build/scan/desk.r3d /data/local/tmp/desk.r3d; adb shell chmod 644 /data/local/tmp/desk.r3d
adb shell run-as $P mkdir -p files/scans; adb shell run-as $P cp /data/local/tmp/desk.r3d files/scans/20261225_120000_DESK.r3d
# 書き出しボタンの確認用に、中身の同じファイルを生データの代わりに置く
adb shell run-as $P cp /data/local/tmp/desk.r3d files/scans/20261225_120000_DESK.zip
adb shell am start -n $P/.RecordActivity --es file /data/data/$P/files/scans/20261225_120000_DESK.r3d; sleep 12
shot 13_scan; adb shell input tap 190 1903; sleep 2; shot 14_scan_lines
adb shell input tap 540 1903; sleep 2; shot 15_scan_lines_distance; adb shell input tap 190 1903; sleep 2
adb shell input swipe 300 900 800 700 400; sleep 2; shot 16_scan_turned
adb shell input tap 540 2170; sleep 3; shot 16b_exported; adb shell ls -l /sdcard/Download | tee shots/download.txt; adb shell wc -c /data/data/$P/files/scans/* | tee -a shots/download.txt
adb shell input tap 190 2033; sleep 12; shot 17_record_screen
adb logcat -d | grep -E "realtime3D|AndroidRuntime|FATAL|onnxruntime|CameraX" | tail -150 > shots/log.txt
exit 0
