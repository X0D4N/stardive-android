# Stardive for Android

This fork ports Stardive to Android. The iOS sources it was ported from are kept at the
repository root, unchanged, as the reference: `App/`, `Core/`, `Shared/`, `Widgets/`, `vendor/`,
`project.yml` and `tools/` are exactly as they are upstream. Everything that builds the Android
app is new and lives beside them.

Changes from the original work: the Android app (`app/`, `build.gradle.kts`,
`settings.gradle.kts`, `gradle/`), this file, and the Android section of `README.md`. The
Apache-2.0 licence and the upstream `NOTICE` are kept as they were.

## Build

You need JDK 17 and the Android SDK (platform 35, build-tools 35). No Mac, no Xcode, no signing
certificate beyond the debug one:

```sh
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Then, on the phone:

1. Open Stardive and tap **API keys**: an OpenRouter key (or Cerebras and GMI Cloud) and a Soniox
   key. They are encrypted with a key in the Android Keystore.
2. Tap **Accessibility** and turn Stardive on. This is the phone's eyes and hands; without it the
   agent can neither read the screen nor touch it.
3. Tap **Allow overlays** so the status chip can show over other apps. Without it the ongoing
   notification carries the same status.
4. Tap **Talk**, leave the app and speak. "Open the calculator and multiply twelve by twelve."

## What maps to what

| iOS | Android | Notes |
|---|---|---|
| `Core/StardiveProtocol` | `protocol/Contract.kt` | Same types: `ScreenElement`, `Observation`, `Action`, `PhoneControl`, `ActionModel`, `SpeechEvent`, `AgentStatus`. |
| `Core/ActionModels` | `actionmodels/` | `ActionLine`, `ActionLineParser`, `ActionPrompt`, `ChatCompletionsActionModel`, `ChatCompletionsReply`, `FallbackActionModel`, `RetryingActionModel`, `ServerSentEventDecoder`, `Presets`, `ModelCoordinates`, `ActionModelError` — line for line, same tolerances and same failure rules. |
| `Core/AgentLoop` | `agentloop/` | `AgentLoop` with early start, interruption, corrections, the risk countdown, `ScreenTrust`, `ElementListSettling`, `RiskGate`, `Transcript`, `LocalCommand`, `TaskMetrics` — same behaviour and same timings. |
| `Core/SonioxSpeech` | `speech/` | Same websocket protocol, same pings, same reconnect-and-replay ledger, same local fallback endpoint. OkHttp carries the socket instead of `URLSessionWebSocketTask`. |
| `Core/RunnerClient` + `vendor/iCTRL` | `phone/` | The 28k-line XCUITest runner and its RPC client have no Android equivalent and are not ported. `AccessibilityPhoneControl` reads Android's accessibility tree and dispatches accessibility gestures; a batch of taps is one gesture with several strokes, as iCTRL's grouped tap was one request. |
| `App/` (SwiftUI + Live Activity) | `app/` | `MainActivity` is the one screen, `StardiveService` keeps the session alive in the background, `StatusSurface` is the floating chip in place of the Dynamic Island, `SecretStore` uses the Android Keystore, `MicCapture` records 16 kHz PCM16 with `AudioRecord`. |

## Deliberate differences

These are the places the Android app does something the iOS app did not, or cannot:

- **The system prompt** says the model operates an Android phone, and points at the floating
  status chip rather than the Dynamic Island pill. Every instruction it gives the model is
  otherwise identical.
- **Speech needs a Soniox key.** iOS fell back to Apple's on-device recogniser when no Soniox key
  was stored; Android's `SpeechRecognizer` cannot stream a continuous session the way the loop
  needs, so the app reports the missing key instead of silently degrading.
- **Element kinds** are Android's: `Button`, `TextField`, `StaticText`, `Switch`, `Image`, and so
  on. Android's keyboard is a separate window and never appears in the app's tree, so keys are
  not listed and the model types text with `type` instead of tapping keys. The iOS keypad-grid
  heuristic for an unlisted "=" therefore has nothing to do here.
- **`type` appends.** Android sets a field's text in one call, so Stardive appends to what the
  field already holds, which is what typing into it would do.
- **`open`** resolves an app by its launcher label through `PackageManager`, where iOS used the
  app's display name.
- **No debug server.** The iOS build had an HTTP debug endpoint in `DEBUG` builds; the Android app
  shows the same log lines on screen instead.
- **No widgets, no Siri intents.** Android's equivalent is the notification's Stop and Cancel
  actions, plus the launcher icon.

## Not yet done

- The app has been built and its APK inspected, but not yet run on a phone: no device was
  available while porting. The first run will need a pass over element listing on real screens.
- `project.yml` and `vendor/` are untouched, so the iOS build still works from this fork.
