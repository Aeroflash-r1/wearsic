# Contributing

Bug reports, doc fixes, translations and code are all welcome. Wearsic is a
Wear OS app plus a self-hosted server, both in this repository.

The app is **Apache-2.0** and the server is **GPL-3.0** (it bundles the
GPLv3 NewPipeExtractor). By contributing you agree that your changes can
be distributed under the license of the component you changed (see
`LICENSE`, `wearsic-server/LICENSE` and `NOTICE`).

By taking part you agree to follow the
[Code of Conduct](CODE_OF_CONDUCT.md).

## Workflow

1. Fork the repo and branch off `main`. Names like `fix/queue-reorder`,
   `feat/offline-mode` or `docs/termux-typos` are fine.
2. Keep commits focused on one thing.
3. Run the tests below.
4. Open a pull request against `main`. Say what changed and why, and link the
   issue if there is one.

If you're planning something large, open an issue first. It's easier to agree
on the approach before you spend a weekend on it.

## Development setup

For the app you'll want Android Studio and JDK 21 (the app's Gradle toolchain is
Java 21; the bytecode still targets Java 11). Build it with:

```bash
./gradlew :app:assembleDebug
```

For the server (Java 17 or newer at runtime):

```bash
./gradlew :wearsic-server:installDist
```

Running it on a phone is covered in
[TERMUX_SERVER_GUIDE.md](TERMUX_SERVER_GUIDE.md), and the module notes are in
[wearsic-server/SETUP.md](wearsic-server/SETUP.md).

## Tests

```bash
./gradlew :app:testDebugUnitTest        # app
./gradlew :wearsic-server:test          # server
./gradlew test                          # everything
```

A PR should leave the suite green. If something fails for reasons unrelated
to your change, mention it in the description.

Robolectric has no linux-aarch64 runtime, so `app/build.gradle.kts` excludes
the Robolectric-only classes on ARM Linux; they run on x86_64 CI and Macs.

UI screenshots are regenerated with Roborazzi (writes PNGs under
`app/src/test/screenshots/`):

```bash
./gradlew :app:testDebugUnitTest --tests "com.wearsic.app.ScreenGalleryTest" -Proborazzi.test.record=true
```

## Style

Follow the normal Kotlin style and try to match the code around you. Small,
reviewable PRs get merged faster than large ones. Commit messages should start
with a short imperative summary; details can go below it. Don't reformat
unrelated files in the same PR.

## What's useful

UI work (Compose screens, animations, accessibility), server reliability
(extraction speed, retries, caching), documentation, and translations all
help. A good bug report with reproduction steps and versions is just as
valuable as a patch.

For big changes, open an issue or discussion first so we can agree on the
direction.
