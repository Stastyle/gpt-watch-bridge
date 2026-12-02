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

1. `BluetoothAdapter.getProfileProxy(HEADSET)` → `BluetoothHeadset.startVoiceRecognition(device)`.
   The Bluetooth stack opens SCO to the headset itself. AudioService sees that as an *external*
   SCO link (`SCO_STATE_ACTIVE_EXTERNAL`), and its `preferredCommunicationDevice()` then returns the
   SCO device ahead of whatever device the voice app asks for (ChatGPT asks for the speaker).
2. If the headset refuses voice recognition or SCO does not come up within the timeout, the bridge
   falls back to `AudioManager.setCommunicationDevice(<SCO device>)`, then to the legacy
   `AudioManager.startBluetoothSco()`. These keep the bridge service alive as the requesting client
   and may be overridden by the app that owns the audio mode; the result line says which method won.
3. `stop` calls `stopVoiceRecognition(device)` (and undoes any fallback), closing the link.

The bridge runs as a foreground service while the link is active (a silent notification with a
**Stop** action). It stops itself when the headset closes SCO or disconnects.

## Driving it from Touchless (Shizuku)

```sh
# open the voice link to the watch (address optional: without it the first HFP device whose name contains "Watch" is used)
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action start --es address AA:BB:CC:DD:EE:FF

# then start the assistant; it now talks through the watch
input keyevent 219

# close the link
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action stop

# what is going on
am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action status
```

Optional extra: `--ei timeout_ms 4000` (per-attempt wait for SCO, 500 to 20000 ms).

### Result

Every command ends with one `RESULT` line, written to logcat and to
`/sdcard/Android/data/com.stastyle.gptwatchbridge/files/last_result.txt`:

```
RESULT action=start ok=true method=voice_recognition device=AA:BB:CC:DD:EE:FF name="Galaxy Watch Ultra" audio_connected=true sco_on=true comm_device=bluetooth_sco audio_mode=0 elapsed_ms=812
RESULT action=start ok=false device=AA:BB:CC:DD:EE:FF attempts=voice_recognition:refused,set_communication_device:timeout,start_bluetooth_sco:timeout reason=sco_timeout
RESULT action=stop ok=true method=voice_recognition device=AA:BB:CC:DD:EE:FF audio_connected=false sco_on=false
RESULT action=status ok=true active=false hfp_devices=AA:BB:CC:DD:EE:FF|Galaxy Watch Ultra|idle sco_on=false comm_device=earpiece audio_mode=0
```

```sh
logcat -d -s GptWatchBridge:I | tail -n 20
cat /sdcard/Android/data/com.stastyle.gptwatchbridge/files/last_result.txt
```

Failure reasons: `bluetooth_off`, `no_headset_profile`, `no_connected_hfp_device`,
`device_not_hfp_connected`, `sco_timeout`, `permission_denied`, `foreground_refused`.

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
