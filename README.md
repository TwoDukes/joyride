# Joyride Community

Talk to Skydive while it helps you use your Android phone. Ask it to point something out, draw on screen or operate an app with you. This is an unofficial fork of [Joyride](https://github.com/fundotinc/joyride) by fun.inc, independent of OpenAI.

**Version 1.0.0 · Android 13+ · ARM64**
Your ChatGPT account needs Skydive access. The app does not include an account, subscription or credits.

## Get started

1. Extract the installer ZIP and open the APK on your phone. Only install a copy from a source you trust.
2. Open **Joyride Community** and sign in with your own account in the browser.
3. Follow the app’s setup to enable **Joyride Community Controls** in Android Accessibility. This lets it inspect the active window, tap, swipe and type for you.
4. Tap **Start**, allow microphone access and approve screen sharing. Try asking “Point to the clock without tapping anything.”
5. Tap **Stop**, use the session notification or lock your phone when done. Check that screen sharing has stopped.

Calls share your screen and microphone with OpenAI and can use credits. Close private content before starting and supervise every action. Avoid showing passwords, payment details and private notifications.

## Everyday controls

- **Memory** starts off. Turn it on to let Skydive pick up earlier conversations. Skydive can request all eligible saved history. [Storage and privacy](docs/memory.md)
- **Session length** defaults to ten minutes. Choose another duration or allow a call to run until you stop it or lock the phone. A service can still end a call earlier.
- **Controls & drawing** sets caption lifetime, drawing limits, gesture options and a small optional editing toolbar.
- **Recent sessions** shows the last ten calls with durations and end reasons.
- **Setup & account** lets you add a home screen widget or Quick Settings tile, replay setup or sign out.

## Verify an installer

The release package is `inc.fun.joyride.community`. Its public signing certificate SHA-256 fingerprint is

```
bd3585b52a8b09cf1498e5087fbce7de77fc61834c7daa0b3bfb276bdcf205c0
```

Run `apksigner verify --print-certs Joyride-Community-1.0.0.apk` with Android SDK Build Tools to compare the certificate. Community installs separately from other editions. Keep it installed when updating to retain local memory.

## Build from source

Use JDK 21, Android SDK platform 37.0, Build Tools 37.0.0 and Node.js 24 or later. Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
git clone --branch community --single-branch https://github.com/TwoDukes/joyride.git
cd joyride
./scripts/release.sh
```

The release script runs tests and lint and produces an **unsigned** APK. The release key is private. For local testing, run `./gradlew :app:assembleDebug` to build a separately identified development app.

[MIT license](LICENSE) · Original project by Thomas Dimson and contributors.
