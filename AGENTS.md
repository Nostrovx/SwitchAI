# SwitchAI VoiceFix development guide

This guide applies to the whole repository. Use the existing checkout in an isolated cloud task. Create a worktree only if requested. The README describes upstream SwitchAI. For VoiceFix behavior, check the Kotlin sources, manifest, `app/build.gradle.kts` and `.github/workflows/android.yml`.

## Build and check a change

Run from the repository root. Use the Gradle wrapper (9.8.1), Temurin JDK 22 as in CI, Java 21 source/target, Android platform 37 and Build Tools 36.0.0. Minimum API is 26. Plugin and library versions live in `gradle/libs.versions.toml`. In the prepared cloud checkout, use the environment startup instructions or these shell settings.

```bash
cd /workspace/SwitchAI
export JAVA_HOME=/workspace/jdk-22.0.2+9 ANDROID_HOME=/workspace/android-sdk
export GRADLE_USER_HOME=/workspace/.gradle ANDROID_USER_HOME=/workspace/.android
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/36.0.0:$PATH"
if [ -n "${HTTPS_PROXY:-}" ]; then
  proxy=${HTTPS_PROXY#*://}
  proxy=${proxy##*@}
  export GRADLE_OPTS="-Dhttps.proxyHost=${proxy%:*} -Dhttps.proxyPort=${proxy##*:} -Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts"
fi
```

The Sherpa-ONNX Android library is a local build input. Keep the AAR untracked. Use the exact revision and SHA-256 from CI. If the pin changes, update these instructions with it. For a proxy 403, check the redirect host as well as `huggingface.co` (currently `us.aws.cdn.hf.co`). Never substitute a same-named binary with a different hash.

```bash
set -e
aar=app/libs/sherpa-onnx-1.12.20.aar
hash=f12576580e15149fb8727b7027f424c20392ef50edf4cbcb02bdf2985d9ea2ea
if [ ! -e "$aar" ]; then
  mkdir -p app/libs
  tmp=$(mktemp)
  curl -fsSL --retry 3 -o "$tmp" https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/8d4c5a32ac023c588e1a6532f187e0d17e46765e/android/aar/1.12.20/sherpa-onnx-static-link-onnxruntime-1.12.20.aar
  echo "$hash  $tmp" | sha256sum -c -
  mv "$tmp" "$aar"
fi
echo "$hash  $aar" | sha256sum -c -
bash gradlew --max-workers=4 lint
bash gradlew --max-workers=4 test
bash gradlew --max-workers=4 assembleDebug
```

Inspect `app/build/reports/lint-results-debug.html` and any test results. The JVM suites under `app/src/test/` cover gesture timing, HFP parsing, heartbeat probes, session gaps and hang-up expiry. Check `app/build/test-results/testDebugUnitTest/` for counts. Report `NO-SOURCE` as zero tests executed. Use a real Android phone and headset for Bluetooth, keyguard and background changes. A successful build cannot establish those behaviors.

## Architecture and entry points

The single `:app` module uses Kotlin, Android Views, View Binding, preferences and AIDL. Paths below are relative to `app/src/main/java/com/wstxda/switchai/`. Check component declarations in `app/src/main/AndroidManifest.xml`, resources in `app/src/main/res/` and IPC contracts in `app/src/main/aidl/com/wstxda/switchai/service/`.

- `SwitchAI.kt` initializes theming and dynamic shortcuts. `activity/MainActivity.kt` hosts settings. `fragment/preferences/MainPreferencesFragment.kt` adds VoiceFix controls programmatically. Preserve preference keys and defaults across upgrades.
- `service/DigitalAssistantService.kt` and `service/AssistantService.kt` are short-lived **activities** derived from `AssistantActivity`. Android ASSIST can show `AssistantSelectorActivity` or launch the selected assistant. VOICE_ASSIST uses the selected assistant. Follow `utils/Assistant.kt`, `utils/AssistantsMap.kt`, `assistant/` and `logic/AssistantLauncher.kt`. Check selector, tile, widget and shortcut paths when changing dispatch.
- `assistant/ChatGPTAssistant.kt` and the headset fast path use ACTION_VIEW for `https://chatgpt.com/voice` scoped to `com.openai.chatgpt`. ChatGPT owns its microphone, audio route and background conversation. SwitchAI finishes the launcher activity. Preserve the exported deep link and avoid assuming a successful intent started a session.

## Headset commands and Shizuku

1. For ACTION_VOICE_COMMAND, `AssistantService` checks for `chatgpt_assistant` and voice input enabled. With an active tracked Voice session it requests hang-up and holds media resume through cleanup. Otherwise it snapshots playback and screen state when controls are available. The optional Bluetooth HEADSET handshake acknowledges voice recognition for 220 ms on successful start, then stops it before launch. Skip reset during calls or communication and fall back when Bluetooth access is unavailable. Android 12+ checks BLUETOOTH_CONNECT. Never bypass a genuine device lock.
2. `service/VoiceControlService.kt` is an Android notification listener. Grant **VoiceFix controls** notification access. It tracks only ChatGPT's `voice_mode_ongoing_v2` channel, including manual launches. A fresh notification starts both monitors. Key changes refresh volume monitoring and invalidate earlier events while keeping the HFP reader. `VoiceAbsence` delays teardown until a fresh empty snapshot after 1.5 s (8 s during communication audio, 400 ms for a requested end). A repost cancels teardown. Keep restoration and closing sounds behind that check. Disconnect clears state and requests bounded rebinds. Reconnection scans active notifications quietly.
3. `VoiceHfpMonitor` requires a running, authorized Shizuku API 11+ binder. It binds the non-daemon `VoiceHfpShellService` only while tracking Voice. The shell follows main/system logcat for `bt_btif_hf`, `oplus_btif_hf` and `HeadsetStateMachine`. Keep raw logs private. Pass typed events through `IVoiceHfpMonitor` and `IVoiceHfpCallback`. Preserve binder death cleanup, generation guards, transaction IDs and callback order. Review the Shizuku service version when changing IPC.
4. The headset interprets the physical double-tap. SwitchAI recognizes CHUP hang-up events or another VOICE_COMMAND. It does not count taps. Speaker SPK/VGS or stack volume type 0 can trigger mute even at a volume limit. Ignore microphone gain type 1. Reject pre-start and future events. Allow up to 3 s for speaker commands and 5 s for hang-up. Shell duplicate windows are 1 s for hang-up and 500 ms for speaker commands.
5. The shell emits a session-specific `VoiceFixProbe` marker every 2 s. Only a fresh echo through the filtered reader renews the heartbeat. Check `HfpEvents.kt` for accepted events and deduplication. The listener reconciles every 2 s during Voice and 5 s when idle, requires two empty polls for a missed removal and checks HFP health (8 s heartbeat timeout, 10 s startup/restart guard). A healthy reader cannot prove an OEM emits the expected headset events.

Keep the generic optional `logic/ShizukuLauncher.kt` activity launcher separate from VoiceFix services. `MainActivity` can request rebind with existing access. `VoiceNotificationRecovery` provides explicit repair or opt-in post-update recovery for a previously granted listener. Keep repair scoped to the fixed owner-user component and respect revocation.

## Mute, hang-up and restoration

- `VoiceVolumeMonitor` requires MODE_IN_COMMUNICATION and a stable SCO or BLE headset. It samples call and legacy SCO levels and restores gain up to six times. `MuteGestures` arms explicit commands after 400 ms and volume deltas after 1.8 s. Coalesce inputs for 120 ms. Guard subsequent explicit commands for 600 ms after success or 300 ms after failure. Suppress gain echoes for 900 ms after success. Route loss resets pending state. Keep hang-up independent of mute setup.
- `VoiceControlService` refetches the matching notification and requires a unique action. Respect authentication and cellular call guards. For mute, use Android MUTE/UNMUTE semantic actions or exact English fallback labels. Reject contradictory metadata. An action describes the **next** operation. A sent PendingIntent does not confirm state. Wait for the opposite action on the same key within 2.5 s. A deliberate new speaker command may supersede an unconfirmed request after 1.1 s. Never automatically resend a mute toggle. `VoiceMuteFeedback` uses a private AudioTrack for two low mute tones or one high unmute tone. Never toggle the global microphone or force a communication route.
- `endVoice()` rechecks an unavailable action once after 350 ms. Successful sends debounce for 2 s and get one retry after 1.8 s. A retry requires the same session, key and active action, and expires 3 s after the gesture was handled. Check removal and actual audio cessation. The VOICE_COMMAND path releases its media hold in `finally`.
- Prefer playback captured within 30 s before launch. Manual starts can use a currently playing or recently paused session. Pause only the captured token during Voice. After 900 ms, retry for up to 15 s while communication clears or the player settles. Resume only an eligible paused session when nothing else is playing. A replacement needs a unique same-package controller and matching nonblank media ID. Preserve generation checks to cancel stale work.
- For an initially dark display, wait 800 ms after confirmed session end and recheck session, notification absence and interactivity. `VoiceScreenRestoreShellService` requires one recognized owner-user foreground activity (ChatGPT or the VoiceFix launcher). Use KEYCODE_SLEEP only. Skip ambiguous states and other foreground apps.
- `ChatGptHealthMonitor` is opt-in. Preserve explicit user choices. It checks one minute after connection and every five minutes thereafter, gated by Voice absence, normal audio and a minute of grace after launch preparation or session end. `ChatGptHealthShellService` verifies owner UID, cached state, PID and at least 80% estimated heap use before background-only `am kill`, with a 30-minute cooldown. Preserve these checks. Never force-stop ChatGPT or clear its data.

## Local Voice Lab

`activity/LocalVoiceActivity.kt` is foreground-only. It needs RECORD_AUDIO, waits when the listener reports Voice active and stops recognition and TTS in `onPause`. Keep generation and utterance guards, release native resources and stop listening before speaking or launching ChatGPT.

- `LocalVoiceModel.kt` downloads and verifies Vosk Small English. Vosk supports free speech or command grammar. `WhisperLocal.kt` downloads Whisper Base English INT8 for Sherpa CPU inference. Keep model files under private `filesDir/local-voice`. Preserve hash verification for the Vosk archive and Whisper weights, and size checks for the Whisper token table.
- Both use 16 kHz audio. Whisper uses `AdaptiveVoiceGate` with 20 ms frames, 300 ms calibration, adjustable silence and a 12 s segment limit. Compare endpoint and decode latency separately.
- Recognition runs locally after download. System TextToSpeech may use the network unless strict offline mode selects an installed local English voice. Echo completion, error or timeout precedes relistening or an enabled GPT command launch.

## Diagnose before changing behavior

Use **Voice reliability diagnostics → Export TXT** soon after a failure. `VoiceDiagnostics` keeps a bounded 128 KiB local event log. Its status header describes export time. **Voice audio route / diagnostics** shows a sample taken near launch. Neither establishes the route at failure time. Record device, OS, headset, ChatGPT version, locale, session age, lock state and exact gesture times. Keep transcripts, raw notifications, unrelated logs and secrets out of reports.

| Symptom | Evidence to compare on a device |
| --- | --- |
| Intermittent mute | Follow speaker callback or volume delta → route/arming/suppression → request → confirmation → tone. Test at min/max gain, after a route change and with spaced gestures. Distinguish a missing chime from a failed toggle. |
| Double-tap after long use | Compare short and long sessions, screen on and off. Check listener status, HFP heartbeat/restarts, CHUP callback age, notification key, end availability, send and retry. Check whether the headset delivered VOICE_COMMAND instead. |
| Voice disappears on app switch | Compare direct ChatGPT launch with headset launch, switching to Home and to an audio app. Check ChatGPT Background Conversations, OS battery restrictions, audio mode, notification replacement, explicit hang-up and health history. Distinguish lost controls from a stopped conversation. |

Trace a missing event through `VoiceHfpShellService.start`, `VoiceHfpMonitor` callbacks and `VoiceControlService`. For mute, inspect `VoiceVolumeMonitor.sample` and `suppressFeedbackEcho`. Preserve pending gestures when delayed feedback arrives. For an apparent close, check the chronology of `onNotificationRemoved`, listener disconnect, `endVoice` and any `VoiceFixHealth` recycle. Check whether the notification recovered during the grace period.

Repeat with Shizuku unavailable, playback initially paused or playing, and an unrelated app foreground. Verify no unintended media start, screen sleep, phone-call interference or mic capture after leaving the lab.

## Versioning, signing and distribution

1. For a VoiceFix build intended for distribution, follow recent history in `app/build.gradle.kts`. Increment `versionCode` above the last distributed build and advance the debug `versionNameSuffix`. At v2.4.14 these are 438 and `-voicefix-v2.4.14`. Keep upstream `versionName` separate. Update the application label in `AndroidManifest.xml` and verify both the label and packaged version.
2. Preserve namespace and base ID `com.wstxda.switchai` and debug suffix `.voicefix2`. The installed VoiceFix ID is **`com.wstxda.switchai.voicefix2`**. Recovery and screen guards reference it. `assembleRelease` uses the unsuffixed ID. Distribute the verified **debug** variant for this fork.
3. In-place updates require the existing signing identity. Gradle uses `VOICEFIX_KEYSTORE_PATH` and `VOICEFIX_KEYSTORE_PASSWORD` for the persistent PKCS12 alias `voicefix`. Without the path it uses ordinary debug signing. CI restores the key from `VOICEFIX_KEYSTORE_B64` and the password secret on non-PR runs. Never log or commit key material. Treat PR and default local builds as test-only.
4. Run all checks above. Compare the signer SHA-256 against a trusted previous VoiceFix APK, confirm the ID/version, then test an authorized in-place update on a test device. Verify settings, notification access and Shizuku authorization afterward. On signer mismatch, stop and obtain the correct signed artifact. Uninstalling can erase user data.

```bash
apk=app/build/outputs/apk/debug/app-debug.apk
apksigner verify --verbose --print-certs "$apk"
aapt2 dump badging "$apk" | grep -E '^package:|^application-label:'
sha256sum "$apk"
```

Android CI runs on main pushes, pull requests to main and manual dispatch. Retrieve `app-debug` (14 days) and `reports` (7 days) from the intended run. CI uploads artifacts only. The built-in updater points to upstream `WSTxda/SwitchAI`. For an authorized fork release, attach the verified APK, checksum, version and test notes to the intended fork release. Do not publish as part of a routine build.
