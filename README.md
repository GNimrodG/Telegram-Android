# Telegram for Android, patched

An unofficial personal fork of [Telegram for Android](https://github.com/TelegramMessenger/Telegram-Android). It is not affiliated with or endorsed by Telegram.

What it changes:

- **Android Auto**: messages show up in the car, are read aloud and can be answered by voice. Telegram is also one of the car's media apps, with the music from your chats, and the sound of full-screen videos plays there.
- **OpenStreetMap maps**: live location and the other map screens work without Google Play Services or a Google Maps key. Choose it in Settings > Privacy and Security > Map Provider; it is automatic when Play Services is missing.
- **Private zones**: live location sharing stops by itself when you enter a zone, such as your home, and a share that you start inside one waits until you have left. Set them up in Settings > Privacy and Security > Private Zones.
- **Fixes for known bugs**, many from upstream's open pull requests:
  - All chats show up in the chat list after logging in, and a failed request no longer stops it from loading.
  - The app does not stay on "Connecting" after a short network loss.
  - Forum groups notify about every new message.
  - A notification goes away when the message is read on another device.
  - Photos, stickers and GIFs show up in a notification as soon as they are downloaded, and the animated ones play there.
  - A reply from a notification does not quote the last message in private chats.
  - Single shared and pasted photos are sent in HD when HD is selected.
  - Text shared together with several files is kept.
  - A Bluetooth headset connected during a call is used.
  - Music can resume after a voice message.
  - The passcode screen covers the whole screen.
  - The animation timer stops when nothing is animated, which saves battery.

## Install

Add this repository in [F-Droid](https://f-droid.org) (Settings > Repositories) and install "Unofficial Telegram" from it. Updates arrive there too:

```
https://gnimrodg.github.io/Telegram-Android/fdroid/repo
```

[Its page](https://gnimrodg.github.io/Telegram-Android/fdroid/repo/) has the same link with the fingerprint of the repository's key. The app needs a 64-bit ARM phone and cannot be installed next to Telegram's own beta app, because it has the same package name.

Or download the APK from the [releases](https://github.com/GNimrodG/Telegram-Android/releases). It is the same file, so F-Droid can update it later.

## How it is put together

This repository holds only the differences. Upstream is never edited:

| Path | What it is |
|---|---|
| `telegram/` | Upstream, as a submodule pinned to one commit. Never edit it |
| `patches/` | The edits to upstream's files, one labelled patch per change ([how they work](patches/README.md)) |
| `overlay/` | New files, at the path they have inside upstream's tree |
| `telegram-patched/` | Generated and git-ignored: the pin + `patches/` + `overlay/`. Work and build here |
| `scripts/` | `patches.mjs` manages all of the above, `build-apk.sh` builds the app, the rest is for publishing |
| `fdroid/` | What the F-Droid repository says about the app |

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

## Publishing

The **Build** workflow builds every change on `main`, signs it and publishes it in the F-Droid repository on GitHub Pages, which keeps the 4 newest versions, and as a [release](https://github.com/GNimrodG/Telegram-Android/releases), which stays. The build number is the number of commits on `main`, so never rewrite its history: phones would not see the next version as an update.

To set it up, once:

1. Create the keys with `node scripts/create-keys.mjs`, and back them up. They cannot be replaced later.
2. Set the repository secrets: `gh secret set -f <keys folder>/secrets.env`, and the same for your `telegram-api.env`. A Google Maps key must be restricted to `org.telegram.messenger.beta` with the SHA-1 that step 1 printed, and to the Maps SDK for Android.
3. Set up push notifications. Without this, messages only arrive while the app is running:
   - In the [Firebase console](https://console.firebase.google.com), create a project and add an Android app with the package name `org.telegram.messenger.beta`. Download its `google-services.json` and set it as a secret: `base64 -w0 google-services.json | gh secret set GOOGLE_SERVICES_JSON`.
   - In the project's settings, under Service accounts, generate a private key and upload it at [my.telegram.org](https://my.telegram.org/apps) as the app's FCM credentials. Telegram sends the notifications with it. Keep it private: it does not belong in the repository or its secrets.
4. In the repository's settings, under Pages, choose **GitHub Actions** as the source.

Anyone can read the API credentials out of a published APK, as with every Telegram app. Without the secrets the workflow only checks that the app builds.

## Upstream updates

The **Update upstream** workflow does this every day: it moves the pin to upstream's newest commit, replays the patches and commits the result to `main`. Then it builds and publishes the app. A version that does not build is not published, but nobody has tried out one that does.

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
