# Telegram for Android, patched

An unofficial personal fork of [Telegram for Android](https://github.com/TelegramMessenger/Telegram-Android). It is not affiliated with or endorsed by Telegram.

What it changes:

- **Android Auto**: messages show up in the car, are read aloud and can be answered by voice.
- **OpenStreetMap maps**: live location and the other map screens work without Google Play Services or a Google Maps key. Choose it in Settings > Privacy and Security > Map Provider; it is automatic when Play Services is missing.
- **Private zones**: live location sharing stops by itself when you enter a zone, such as your home, and a share that you start inside one waits until you have left. Set them up in Settings > Privacy and Security > Private Zones.

## How it is put together

This repository holds only the differences. Upstream is never edited:

| Path | What it is |
|---|---|
| `telegram/` | Upstream, as a submodule pinned to one commit. Never edit it |
| `patches/` | The edits to upstream's files, one labelled patch per change ([how they work](patches/README.md)) |
| `overlay/` | New files, at the path they have inside upstream's tree |
| `telegram-patched/` | Generated and git-ignored: the pin + `patches/` + `overlay/`. Work and build here |
| `scripts/` | `patches.mjs` manages all of the above, `build-apk.sh` builds the app |

The layout and `scripts/patches.mjs` come from [matty/VRCX-Headless](https://github.com/matty/VRCX-Headless).

## Set up

Needs git and Node.js 20 or newer.

```bash
git clone https://github.com/GNimrodG/Telegram-Android.git    # without --recursive
cd Telegram-Android
node scripts/patches.mjs apply     # fetches upstream and creates telegram-patched/
```

## Build

On Linux with Docker. Put your own API credentials in `telegram-api.env` (the top of `scripts/build-apk.sh` says which), then:

```bash
node scripts/patches.mjs libs      # upstream's native libraries, several GB; again after an update
scripts/build-apk.sh
```

Or open `telegram-patched/` in Android Studio.

## Upstream updates

The **Update upstream** workflow does this every day: it moves the pin to upstream's newest commit, replays the patches and commits the result to `main`. It checks that the patches apply, not that the app compiles, so build before relying on an update.

By hand:

```bash
node scripts/patches.mjs bump      # or: bump <commit>
node scripts/patches.mjs export
git add patches overlay && git commit -m "Upstream: <version>"      # bump already staged the new pin
```

### When an update conflicts

The workflow fails and names the patch; `main` stays on the old version. Run `bump` yourself. It stops at the same patch, whose message says what it is for:

```bash
# fix the conflict markers in telegram-patched/, then
git -C telegram-patched add <files>
git -C telegram-patched am --continue        # or `am --skip` when upstream now does it itself
node scripts/patches.mjs apply --resume
node scripts/patches.mjs export
```

Then commit as above. To give up: `git reset telegram`, then `node scripts/patches.mjs apply --force`.

## License

GPL v2, like upstream ([LICENSE](LICENSE)). `scripts/patches.mjs` is adapted from MIT-licensed code ([notice](scripts/patches.LICENSE)).
