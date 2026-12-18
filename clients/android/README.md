# Freefall for Android

A voice and screen agent for your phone: say or type what you want, and
Freefall looks at the screen, taps, swipes and types until it is done. It
works through an Android accessibility service, so it runs on a normal phone
with no root.

- **Talk, it taps.** A floating bubble with Talk and Stop sits over every app.
  Tap Talk and speak (Arabic, Darija, French, English...), or type in the app.
- **Any model.** OpenRouter, OpenAI, Anthropic, Gemini, or a model server on
  your own network (Ollama, LM Studio). The key stays on the phone, encrypted
  with a key held in the Android Keystore.
- **Safety gate.** Steps that send, pay, delete, call, publish or press Enter
  in a chat always ask first, in every mode. Freefall never types into a
  password field, never shows a password field's text to the model, and never
  acts inside its own app.
- **Three modes.** *Dry run* shows the step it would take with a marker and
  does nothing. *Ask before each step* confirms every step. *Act* only asks for
  risky steps.
- **Stop at any time** with the bubble's Stop button.
- No third-party libraries: Android's own APIs, `HttpURLConnection`, `org.json`.

## Install

1. Download `Freefall-android.apk` (from a build of this branch, or build it
   below) and open it on the phone. Allow "install unknown apps" for your
   browser or file manager when Android asks.
2. Open Freefall and follow the three setup steps:
   1. **Accessibility:** tap Open, choose *Freefall agent*, turn it on. On
      Android 13 and later, if the switch is greyed out ("restricted setting"),
      open Settings > Apps > Freefall, tap the three-dot menu, choose *Allow
      restricted settings*, then try again.
   2. **Microphone:** tap Allow (only used while Talk listens).
   3. **Model:** pick a provider, paste its API key, tap Save key.
3. Type a request and tap Run, or tap Talk on the bubble.

Needs Android 11 or later (screenshots through the accessibility service
arrived in Android 11). Voice uses the phone's speech recognizer (Google app
or Speech Services by Google).

## What leaves the phone

While a request runs: screenshots (scaled to 1280 px on the long edge, JPEG)
and the list of on-screen controls with their text, plus your request, go to
the provider you picked, one step at a time. Password fields' text is never
read into that list. Before the first run with a provider, the app asks you
once. Plain `http://` is refused for anything but your own network
(192.168.x.x, 10.x.x.x, localhost, `.local`). Nothing is captured while no
request runs.

## Build

```bash
cd clients/android
echo "sdk.dir=$ANDROID_HOME" > local.properties   # or let Android Studio write it
./gradlew assembleDebug testDebugUnitTest          # debug APK and unit tests
./gradlew assembleRelease                          # app/build/outputs/apk/release/app-release.apk
```

The release APK is signed with the debug key unless `FREEFALL_KEYSTORE`,
`FREEFALL_KEYSTORE_PASSWORD`, `FREEFALL_KEY_ALIAS` and `FREEFALL_KEY_PASSWORD`
name a keystore of your own.

## Code

| File | What it does |
|---|---|
| `AgentService.kt` | The accessibility service: screenshots, the control list, taps, typing, scrolling, opening apps, the bubble and the marker, voice. |
| `Agent.kt` | The loop: look, ask the model for one step, check it with the gate, act, look again. |
| `Safety.kt` | The gate: modes, risky words in several languages, password fields, Freefall's own app. |
| `Protocol.kt` | The controls as the model sees them, and parsing the model's JSON step. |
| `Models.kt` | The prompt and the four provider APIs. |
| `Prefs.kt` | Settings and Keystore-encrypted keys. |
| `AppMatch.kt` | Finds an installed app by a spoken name (Arabic and French names included). |
| `MainActivity.kt` | Setup, the request box and the activity log. |

The logic (`Agent`, `Safety`, `Protocol`, `Models`, `AppMatch`) is tested
on the JVM: `./gradlew testDebugUnitTest`.

## Limits

- Apps that block screenshots (banking apps, DRM video) give Freefall no
  picture; it then works from the control list alone, or not at all.
- Games and apps drawn on a canvas expose few controls; the model then taps by
  coordinates from the screenshot, which is less reliable.
- It has not run in an emulator in CI yet; the unit tests cover the logic, not
  a real device.
