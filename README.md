<p align="center"><img src="assets/logo.svg" width="128" alt="GPT Watch Bridge logo"></p>

# GPT Watch Bridge

A tiny Android helper, with no UI, that opens the Bluetooth voice link (HFP / SCO) between the
phone and a connected headset such as a Galaxy Watch. Once the link is up, a voice assistant that
is started afterwards (ChatGPT via `input keyevent 219`, KEYCODE_ASSIST) hears through the watch
microphone and answers through the watch speaker instead of the phone.

It is meant to be driven by [Touchless](https://github.com/Stastyle) automations through Shizuku,
until the same capability lands as a native Touchless MCP tool.

| | |
|---|---|
| Package | `com.stastyle.gptwatchbridge` |
| Min Android | 12 (API 31) |
| Permissions | `BLUETOOTH_CONNECT` (runtime), `POST_NOTIFICATIONS` (runtime), foreground service of type `connectedDevice` |
| Entry point | `com.stastyle.gptwatchbridge/.BridgeActivity` (transparent, finishes at once) |
| Logcat tag | `GptWatchBridge` |

## How it works

1. **Privileged path (Shizuku).** A watch such as the Galaxy Watch Ultra only takes SCO once it is
   the *active* HFP device, and `BluetoothHeadset.setActiveDevice` needs `BLUETOOTH_PRIVILEGED`,
   which no normal app can hold. So `BridgeService` binds a Shizuku *user service*
   (`BridgeLinkService`): a process Shizuku starts under the shell identity (uid 2000, which holds
   that permission) and keeps alive while the binding lasts. In it, `HfpLink` makes the headset the
   active device, opens SCO (`startScoUsingVirtualVoiceCall`, else `connectAudio`) and holds it.
   AudioService sees an *external* SCO link and routes communication audio to it ahead of the
   device the voice app asks for (ChatGPT asks for the speaker). Shizuku must be running (it is,
   for Touchless) and the app must be approved once in Shizuku's permission dialog.
2. **Fail fast.** Without the Shizuku server or permission, `start` ends at once with
   `reason=shizuku_server_down` or `shizuku_permission_denied`; nothing else is tried.
3. `stop` releases the link (restoring the previous active device) and unbinds the user service.

The bridge runs as a foreground service while the link is held (a silent notification with a
**Stop** action). The session ends by itself when the watch closes SCO, disconnects, loses its ACL
link, when the user service dies, and in any case after 20 minutes; each end writes an
`RESULT action=ended reason=...` line.

For diagnostics from a shell there is also `ShellMain`, the same logic as a command-line helper:

```sh
CP=$(pm path com.stastyle.gptwatchbridge | head -1 | cut -d: -f2)
CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain start 24:24:B7:E9:DD:81 4000 &   # holds the link
CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain stop
```

## Driving it from Touchless (Shizuku)

```sh
# open the voice link to the watch, then open ChatGPT voice (KEYCODE_ASSIST) once the link is confirmed
# (address optional: without it the first HFP device whose name contains "Watch" is used)
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action start --es address AA:BB:CC:DD:EE:FF

# link only, nothing on screen (tests)
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action start --es address AA:BB:CC:DD:EE:FF --ez open_chatgpt false

# close the link
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action stop

# what is going on
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action status
```

Optional extras: `--ei timeout_ms 4000` (per-attempt wait for SCO, 500 to 20000 ms);
`--ez open_chatgpt true|false` (inject KEYCODE_ASSIST after the link is confirmed, default true);
`--ei comm_mode 0|1|2` (0 nothing; 1, the default, keeps the privileged process in
MODE_IN_COMMUNICATION with a silent voice track while the link is held; 2 also keeps a voice
recorder open). The RESULT line reports `assist=sent|skipped|failed:...` and `comm=...`.

### Result

Every command ends with one `RESULT` line, written to logcat and to
`/sdcard/Android/data/com.stastyle.gptwatchbridge/files/last_result.txt`:

```
RESULT action=start ok=true method=virtual_voice_call device=AA:BB:CC:DD:EE:FF name="Galaxy Watch Ultra" audio_connected=true sco_on=true comm_device=bluetooth_sco audio_mode=0 steps="set_active:true,virtual_call:true" previous_active=none service_pid=21212 max_hold_ms=1200000 elapsed_ms=2812
RESULT action=start ok=false reason=sco_dropped_by_peer device=AA:BB:CC:DD:EE:FF name="Galaxy Watch Ultra" steps="set_active:true,virtual_call:true,dropped_after_ms:48,virtual_call_retry:true,dropped_again_after_ms:51"
RESULT action=start ok=false reason=shizuku_server_down
RESULT action=stop ok=true method=virtual_voice_call device=AA:BB:CC:DD:EE:FF audio_connected=false restored_active=none:true sco_on=false held_ms=81234
RESULT action=ended ok=true reason=sco_closed_by_peer method=virtual_voice_call device=AA:BB:CC:DD:EE:FF held_ms=120
RESULT action=status ok=true active=false shizuku_binder=true shizuku_bound=false sco_on=false comm_device=earpiece audio_mode=0
```

```sh
logcat -d -s GptWatchBridge:I | tail -n 20
cat /sdcard/Android/data/com.stastyle.gptwatchbridge/files/last_result.txt
```

Failure reasons: `shizuku_server_down`, `shizuku_permission_denied`, `shizuku_bind_timeout`,
`bluetooth_off`, `no_headset_profile`, `no_connected_hfp_device`, `device_not_hfp_connected`,
`set_active_device_refused`, `sco_timeout`, `sco_dropped_by_peer`, `permission_denied`,
`foreground_refused`, `busy`. End reasons: `sco_closed_by_peer`, `sco_closed`, `hfp_disconnected`,
`acl_lost`, `shizuku_service_died`, `max_hold_reached`.

### Shizuku must be running

The Shizuku app is installed on the phone, but Touchless does not start its server. Either enable
**Start on boot (wireless debugging)** in the Shizuku app, or start it from a shell:

```sh
APK=$(pm path moe.shizuku.privileged.api | head -1 | cut -d: -f2)
cp $(dirname $APK)/lib/arm64/libshizuku.so /data/local/tmp/shizuku_starter && chmod 755 /data/local/tmp/shizuku_starter
/data/local/tmp/shizuku_starter --apk=$APK
```

The first `start` shows Shizuku's "Allow GPT Watch Bridge to access Shizuku?" dialog; choose
**Allow all the time** once.

### Permissions without a dialog

The activity asks for the runtime permissions the first time it runs. From Shizuku they can be
granted silently instead:

```sh
pm grant com.stastyle.gptwatchbridge android.permission.BLUETOOTH_CONNECT
pm grant com.stastyle.gptwatchbridge android.permission.POST_NOTIFICATIONS
```

### Checking the link on the phone

```sh
dumpsys audio | grep -E "Bluetooth SCO on|mScoAudioState|Active communication device"
dumpsys bluetooth_manager | grep -A3 "HFP:"
```

## Build

Requires JDK 17 and the Android SDK (platform 35).

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
./gradlew :app:assembleRelease       # signed only when keystore.properties exists
```

Release signing reads `keystore.properties` (git-ignored; see `keystore.properties.example`).

## Versions

`v1.xx.yy`: `xx` is the pull-request number, `yy` the commit number within that pull request.
`versionCode` is `xx * 100 + yy`. Every version is listed in [RELEASE_NOTES.md](RELEASE_NOTES.md).
Releases carry the signed APK so that Stas App Hub can pick them up.
