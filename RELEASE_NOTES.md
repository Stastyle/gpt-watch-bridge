# Release notes

Version rule: `v1.xx.yy`, `xx` = pull-request number, `yy` = commit number within that pull request.

## v1.01.03
- Privileged `start`: when the virtual-call SCO does not stay up, the active device is re-asserted
  before the `connectAudio()` fallback. Evidence from the Galaxy Watch Ultra: the virtual call
  brings SCO up, the watch drops it within a second, the stack then clears the active device and
  `connectAudio()` fails with status 13 (no active device). Plain `connectAudio()` with no call in
  progress is refused with status 1119, so the virtual call stays first.
- Release build: suppressed the `BlockedPrivateApi` lint error on the shell-only reflection in
  `ShellContext` (that code runs in `app_process` as the shell user, outside hidden-API limits).

## v1.01.02
- Added a privileged shell entry point (`ShellMain`, run via `app_process` under Shizuku) that, as
  the shell identity, makes the watch the active HFP device (`setActiveDevice`) and opens SCO to it
  (`startScoUsingVirtualVoiceCall`, else `connectAudio`), with a `ShellContext` that boots a system
  context off-process (fills `AppBindData` + `ConfigurationController`, registers the
  `BluetoothServiceManager`) so the Bluetooth adapter is reachable outside an app.
- `start` holds the link and restores the previous active device on exit; `stop` ends the holder.
- Finding on the test phone (Galaxy Z Fold, SDK 37): the mechanism works only from a live privileged
  shell. SCO drops when the helper process exits, and the operation needs `BLUETOOTH_PRIVILEGED`,
  which a normal app cannot hold, so the unprivileged `am start` path cannot deliver it. The
  capability belongs in a persistent privileged host (a native Touchless tool). See the PR for the
  full evidence.

## v1.01.01
- First version. `BridgeActivity` (transparent, started with `am start`) and `BridgeService`
  (foreground, type connectedDevice) open the HFP voice link (SCO) to a connected headset with
  `BluetoothHeadset.startVoiceRecognition`, with `setCommunicationDevice` and `startBluetoothSco`
  as fallbacks; `stop` closes it; `status` reports the HFP devices and audio routing.
- One-line `RESULT` output in logcat (tag `GptWatchBridge`) and in `files/last_result.txt`,
  plus a notification with a Stop action.
- Adaptive launcher icon, status-bar icon and logo.
- Unit tests for command parsing, address normalisation, device choice and result formatting.
