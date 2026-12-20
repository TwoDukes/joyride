# <img src="docs/icon.svg" width="38" height="38" alt=""> Joyride for Android · experimental

This fork of [fundotinc/joyride](https://github.com/fundotinc/joyride) explores a practical question. **Can Skydive pick up an unfinished task on Android after a call ends?** It also adds controls for editing on-screen drawings, choosing when a call stops, and finding out why it ended.

**Build 36 · 5.5.7 · source only** · [Memory design](docs/memory.md) · [Device tests](DIAGNOSTICS.md) · [Build instructions](#build-and-run)

This branch preserves the tested [v0.1.18 base](https://github.com/fundotinc/joyride/tree/v0.1.18). [`main`](https://github.com/TwoDukes/joyride/tree/main) follows upstream separately. Upstream APKs do not include these experiments.

## What's working and what's still open

| Area | Progress |
| --- | --- |
| Task memory | A phone test confirmed that the service accepted an initial snapshot and sent updates that Android saved. The app keeps an encrypted checkpoint and a journal of edits. Memory is off by default. |
| Resume across calls | **Ready for device testing.** A one-time action offers the previous history ID and revision without resending the full snapshot. A successful handshake and actual recall are separate checks. |
| Large histories | [Offline prototype](scripts/archive_lab.py) with 7,500 synthetic records. The Android client still stops on archive or attachment requests. |
| Annotations | Erase individual marks, select and move drawings, or delete a caption. Text fades after five seconds by default. Drawings have no expiry timer. The Edit/Clear toolbar is optional. |
| Session controls | Save a 10, 20, 30 or 60 minute limit, or choose Infinite. Screen-off and lock still end sharing. The widget and Quick Settings tile use the saved duration. |
| Diagnostics | Inspect stop reasons, frame timing and gesture results. Mark the moment a task is forgotten from the notification and check for a change in the session window or revision. |

## Try the memory experiment

Use a harmless task and a screen that doesn't display the answer. For example, invent a name for a fictional project and choose the next action for it.

1. Open **⋯ → Native memory** and enable it. Set **Context diagnostics** to **Log only**. Tap **Start**, discuss the task, then stop manually. In **Session history**, look for a matched revision and a new save.
2. Within eight hours, choose **⋯ → Resume last history once**. Ask “What did we name the project, and what was the next step?” Record what Skydive recalls before giving any hints.
3. Stop and check **Session history → Copy latest**. Compare `Memory checkpoint matched rN` with the last saved revision of the first call. Check whether the second call saved another update.

If the checkpoint is rejected, the app stops startup. Regular **Start** offers a full snapshot under a new history ID when memory is enabled. There is no automatic retry. For sudden context loss during a running call, use the [Lost context marker](DIAGNOSTICS.md#mark-a-lapse-during-a-call).

## Before sharing your screen

This is an unofficial client. During a live call it shares the screen and microphone with OpenAI and can perform actions through Android Accessibility. Use a test screen, supervise actions, and tap **Stop** in the app or tap the ongoing notification to end sharing. Service access and usage charges may apply. Infinite removes the local timer and can consume credits while the device stays awake.

With memory enabled, regular voice starts including the widget and tile send saved task state to Skydive. That state may contain private text, actions and task files. **Disable** keeps the local copy. **Erase** deletes it and disables memory. Session and gesture reports are separate. Review them before sharing.

## Build and run

Use JDK 21, Android SDK 37, Build Tools 37.0.0 and Node.js 24+. Set `JAVA_HOME` and `ANDROID_HOME`. The app targets ARM64 devices running Android 13 or newer.

```sh
git clone --branch experimental https://github.com/TwoDukes/joyride.git
cd joyride
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Joyride Development**, sign in with ChatGPT, and enable **Joyride Development Controls** in Accessibility. Tap **Start** and approve Android's sharing prompts. Debug builds have a separate app ID and data store. The [release script](scripts/release.sh) produces an unsigned APK. No signing keys or prebuilt APKs are included.

### Local checks

```sh
node --test tests/*.test.mjs
./gradlew :app:testDebugUnitTest
python3 scripts/archive_lab.py  # Python 3.10+, synthetic data only
```

Build 36 passed 177 JavaScript and 97 JVM tests. The offline paging lab adds four tests. These checks cover local behavior. Live checkpoint compatibility and reliable recall still need device results.

## Upstream contributions

Two focused fixes have separate pull requests against upstream. The implementations there target the newer codebase.

- [#31 · Render named orange consistently for pens and captions](https://github.com/fundotinc/joyride/pull/31)
- [#32 · Keep picture IDs distinct during H.264 encoder bursts](https://github.com/fundotinc/joyride/pull/32)

Based on Joyride by Thomas Dimson and contributors. [MIT license](LICENSE). This fork is independent of OpenAI.
