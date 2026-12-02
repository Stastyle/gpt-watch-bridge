# Release notes

Version rule: `v1.xx.yy`, `xx` = pull-request number, `yy` = commit number within that pull request.

## v1.01.07
- Failure reason for a missing Shizuku server is now `shizuku_server_down` (was
  `shizuku_not_running`), in the RESULT line, logcat and the failure notification.
- Failure notification reads "ChatGPT מהשעון: החיבור לשעון נכשל" with the reason as text, so Galaxy
  Wearable mirrors the failure to the watch.
- Verified on the phone (v1.01.06): `am start … start --ez open_chatgpt false` held SCO to the
  watch for 147 s with no shell session alive (dumpsys: SCO applied, SCO_STATE_ACTIVE_EXTERNAL,
  active communication device = watch), `stop` released it. The communication-mode hold made no
  difference (control run with `comm_mode 0` also held); the earlier instant drops ended when the
  watch re-established its HFP connection.

## v1.01.06
- `start` is now the whole sequence: link up and confirmed, then KEYCODE_ASSIST (ChatGPT voice) is
  injected by the privileged process itself, so the automation needs no fixed wait. New optional
  extras: `--ez open_chatgpt false` (link only, nothing on screen; default true) and
  `--ei comm_mode 0|1|2` (default 1).
- `comm_mode`: the privileged process puts itself in MODE_IN_COMMUNICATION and plays a silent
  VOICE_COMMUNICATION track (2: also keeps a VOICE_COMMUNICATION recorder) while the link is held.
  Tests the observation that the link to the watch held only while a voice app was in a
  communication session (ChatGPT voice was open during the 00:41-00:48 successes). The RESULT line
  reports `comm=mode:ok,track:ok[,record:...]` and `assist=sent|skipped|failed:...`.
- Command-line helper takes the same `comm_mode` as a fourth argument.

## v1.01.05
- Fail fast: `start` needs the Shizuku path; without the Shizuku server or permission it ends at
  once with `reason=shizuku_not_running` / `shizuku_permission_denied` (the in-app
  `startVoiceRecognition` / `setCommunicationDevice` / `startBluetoothSco` fallback is gone, it
  never worked for a watch that is not the active device).
- Safety: the session ends by itself after 20 minutes (`reason=max_hold_reached`), when the watch
  closes SCO, disconnects HFP, or its ACL link is lost (`acl_lost`); the user service died is also
  handled. Each end releases the link explicitly (previous active device restored), writes an
  `ended` RESULT line and stops the foreground service. All transitions are logged.
- Hebrew notification texts (persistent notification "ChatGPT מהשעון פעיל" while the link is held).
- `status` adds `held_ms`, `service_held`, `active_device`, `active_audio` from the user service.

## v1.01.04
- Privileged path without any Touchless change: `start` now binds a **Shizuku user service**
  (`BridgeLinkService`), a process Shizuku runs under the shell identity (uid 2000, which holds
  `BLUETOOTH_PRIVILEGED`) for as long as `BridgeService` stays bound. It hosts the proven
  `setActiveDevice` + SCO sequence (now in `HfpLink`, shared with the command-line `ShellMain`) and
  holds the link; `stop` releases it and unbinds. The `am start` trigger is unchanged. One-time
  cost: approving GPT Watch Bridge in the Shizuku permission dialog.
- Falls back to the in-app methods when Shizuku is not running or the permission is refused; the
  `attempts` field of the RESULT line says why (`shizuku:not_running`, `shizuku:permission_denied`,
  `shizuku:sco_timeout(...)`).
- `status` reports `privileged`, `shizuku_binder` and `shizuku_bound`; an `ended` line is written
  when the headset closes the link.
- `ResultLine.parse` (with tests) reads RESULT lines back across the binder.
- `start` confirms the SCO link survives 1.5 s before reporting success, retries the sequence once
  if the headset closed it, and otherwise fails with `sco_dropped_by_peer` (the `steps` field shows
  `dropped_after_ms`). Verified on the phone: the full chain (am start, Shizuku permission, user
  service as uid 2000, active device, SCO connected) works; the Galaxy Watch Ultra closed SCO
  ~100 ms after connecting during the night test, which is a watch-side state to investigate.
- Requirement: the Shizuku server must be running (Touchless has its own privileged process and
  does not start it). From a shell: copy `lib/arm64/libshizuku.so` of the Shizuku APK to
  `/data/local/tmp/shizuku_starter`, `chmod 755`, run it with `--apk=<Shizuku base.apk>`; or enable
  "Start on boot (wireless debugging)" in the Shizuku app.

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
