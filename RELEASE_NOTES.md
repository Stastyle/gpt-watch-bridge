# Release notes

Version rule: `v1.xx.yy`, `xx` = pull-request number, `yy` = commit number within that pull request.

## v1.01.01
- First version. `BridgeActivity` (transparent, started with `am start`) and `BridgeService`
  (foreground, type connectedDevice) open the HFP voice link (SCO) to a connected headset with
  `BluetoothHeadset.startVoiceRecognition`, with `setCommunicationDevice` and `startBluetoothSco`
  as fallbacks; `stop` closes it; `status` reports the HFP devices and audio routing.
- One-line `RESULT` output in logcat (tag `GptWatchBridge`) and in `files/last_result.txt`,
  plus a notification with a Stop action.
- Adaptive launcher icon, status-bar icon and logo.
- Unit tests for command parsing, address normalisation, device choice and result formatting.
