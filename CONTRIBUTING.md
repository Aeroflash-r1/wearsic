# Contributing

Bug reports, doc fixes, translations and code are all welcome. Wearsic is a
Wear OS app plus a self-hosted server, both in this repository.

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

For the app you'll want Android Studio and JDK 21 or newer. Build it with:

```bash
./gradlew :app:assembleDebug
```

For the server:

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
