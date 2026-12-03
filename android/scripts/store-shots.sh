#!/bin/bash
# Prints para a ficha da Google Play, tirados do APK de teste no emulador do GitHub (pt, en, es).
set -x
PKG=io.github.mmmartines.guiadovale.debug
ACT=$PKG/com.stardew.wikipt.MainActivity
adb install -r app-debug.apk
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
# barra de status limpa (9:41, bateria cheia, sem notificações)
adb shell settings put global sysui_demo_allowed 1
adb shell am broadcast -a com.android.systemui.demo -e command enter
adb shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm 0941
adb shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false
adb shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4
adb shell am broadcast -a com.android.systemui.demo -e command network -e mobile show -e datatype none -e level 4
adb shell am broadcast -a com.android.systemui.demo -e command notifications -e visible false

for L in pt en es; do
  OUT=shots/$L; mkdir -p $OUT
  adb shell pm clear $PKG
  adb shell am start -W -n $ACT; sleep 4; adb shell am force-stop $PKG
  cat > /tmp/wiki.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="lang">$L</string>
    <boolean name="migrated_v2" value="true" />
    <boolean name="pending_welcome" value="false" />
    <boolean name="my_mods_asked" value="true" />
    <set name="my_mods"><string>sve</string><string>sbv</string></set>
</map>
X
  adb push /tmp/wiki.xml /data/local/tmp/wiki.xml
  adb shell "run-as $PKG sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/wiki.xml shared_prefs/wiki.xml'"
  adb shell cmd uimode night no
  shot() { # nome, espera, extras...
    name=$1; wait=$2; shift 2
    adb shell am force-stop $PKG
    adb shell am start -W -n $ACT --es shot_lang $L "$@"
    sleep "$wait"
    adb exec-out screencap -p > "$OUT/$name.png"
  }
  shot 01-inicio 15
  shot 02-artigo 20 --es shot_page Abigail
  shot 03-busca 22 --es shot_q Parsnip
  shot 04-inicio-sve 15 --es shot_src sve
  shot 05-mod-sve 40 --es shot_page Sophia --es shot_page_src sve
  shot 06-mod-sunberry 40 --es shot_page Sunberry_Village --es shot_page_src sbv
  adb shell cmd uimode night yes
  shot 07-escuro 15 --es shot_src base
  adb shell cmd uimode night no
done
adb logcat -d | grep -E "FATAL|AndroidRuntime" > shots/crash.txt || true
