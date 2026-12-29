# Jarvis for Android

A voice assistant that controls your whole phone and **works without internet**. Say "Jarvis", then what you want.

No account and no ads. Offline, your voice never leaves the phone.

## What it does

| | Say |
|---|---|
| **Phone** | "Open WhatsApp", "volume 40", "turn on Bluetooth", "set an alarm for 6:30 am", "call Rahul" |
| **Any screen** | "Show numbers", then "tap 5"; "scroll down", "go back", "type hello", "read the screen" |
| **College** | "DBMS assignment due Friday", "what's due", "maths attendance is 18 out of 24", "study for 45 minutes" |
| **Every day** | "Remind me to submit the record on Monday", "take a note", "briefing", your own quick commands and routines |
| **Questions** | Anything else goes to Gemini or Claude with your own API key, or to Ollama on your laptop |

## Install

1. Download **Jarvis.apk** from [Releases](../../releases) on an Android 8 or newer phone and open it.
2. Open Jarvis and follow the setup list.
3. If screen control is greyed out: Settings > Apps > Jarvis > three dots > **Allow restricted settings**.

It runs on phones and tablets with 64-bit or 32-bit ARM processors, and on the emulator. The APK is large because the voice engines are inside.

## Voice recognition

Two offline engines work together:

1. **Vosk** listens for "Jarvis", and for a list of about 3,000 commands built from your own apps, contacts and subjects.
2. **Zipformer** (through sherpa-onnx) writes down names and whole sentences, and checks the first one when it isn't sure.

Before either one listens, Jarvis levels the loudness of your voice. If the engines disagree, he asks "Did you mean…?" Offline calls and messages always ask first.

With internet, Google's speech service is used, and its guesses are compared with your commands. To stay offline, turn on **Always listen offline** in settings.

Commands understood offline, including the ones where he asks first:

| | Vosk with a basic command list | Now |
|---|---|---|
| Quiet room | 82% | **95%** |
| Noise and echo | 74% | **80%** |
| Soft, loud, fast, slow, high or low voice | 73% | **90%** |

These are computer-made voices of 11 Indian English speakers reading phone commands, not real people, so treat them as a comparison and not a promise. The two columns come from slightly different sets of the same recordings. In whole sentences, about 1 word in 5 is still wrong, and 1 in 4 with noise.

## Privacy and safety

- **Payment and bank apps:** when one opens, Jarvis turns off his microphone, button and screen control, and closes. The list is in [`Guard.kt`](app/src/main/java/com/jp/jarvis/Guard.kt).
- **Games:** he rests while you play and comes back when you leave.
- **Passwords:** he never types into password boxes.
- **Messages:** they open ready to send. You press send.
- **Screen:** he reads it only when you give a command. Screen control uses Android's Accessibility service, which is powerful: install Jarvis only from a place you trust, or build it yourself.
- **API keys** stay in the app's private storage on your phone.

To let Jarvis switch screen control back on by himself after a payment, run this once from a computer:

`adb shell pm grant com.jp.jarvis android.permission.WRITE_SECURE_SETTINGS`

## Build it

You need JDK 17 and the Android SDK, or just Android Studio.

```
git clone <this repository>
cd <its folder>
./gradlew assembleRelease
```

The first build downloads the voice engines and models, about 450 MB, from their official pages. GitHub Actions builds every push and publishes a release when `versionName` changes.

**Signing:** without your own key, each build gets a temporary one, and Android won't install an update over a build signed with a different key. To use your own, add the repository secrets `JARVIS_KEYSTORE_BASE64`, `JARVIS_KEYSTORE_PASSWORD`, `JARVIS_KEY_ALIAS` and `JARVIS_KEY_PASSWORD`.

## How the code is laid out

| File | Job |
|---|---|
| `Ears.kt` | Records, picks online or offline listening |
| `Loudness.kt` | Levels your voice, notices when you start and stop talking |
| `Commands.kt`, `SoundMatch.kt` | The command list, and matching by sound |
| `ClearVoice.kt` | The Zipformer engine |
| `VoskWake.kt` | The "Jarvis" wake word |
| `Brain.kt`, `Executor.kt` | Understands commands and carries them out |
| `JarvisAccessibilityService.kt` | Screen control |
| `Payments.kt`, `Games.kt`, `Guard.kt` | When to stay out of the way |

## Known limits

- English only, tuned for Indian accents.
- Android doesn't let apps flip Wi-Fi or Bluetooth directly, so Jarvis taps the switch in quick settings. Phone makers name these differently, so it may miss on some.
- Some phones close background apps to save battery. Allow "Keep running" in Setup.
- "Laptop" commands need [Jarvis for Windows](https://github.com/Jprian02/jarvis-laptop) running on the laptop, on the same Wi-Fi.

## Licence

MIT, see [LICENSE](LICENSE). Other people's work used here is listed in [NOTICE.md](NOTICE.md). This is a hobby project and isn't connected to any film, comic or company.
