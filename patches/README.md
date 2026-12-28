# Patches: the fork's edits to upstream's files

One `git format-patch` file per change, in a folder per topic, applied in [`series`](series) order by [`scripts/patches.mjs`](../scripts/patches.mjs). New files don't belong here; they go in [`../overlay/`](../overlay/).

```bash
node scripts/patches.mjs apply          # rebuild telegram-patched/ (also after a pull or a branch switch)
node scripts/patches.mjs export         # telegram-patched/'s commits -> patches/, overlay edits synced
node scripts/patches.mjs status         # pin, patch count, whether telegram-patched/ is up to date
node scripts/patches.mjs which <path>   # the patches that touch an upstream file
node scripts/patches.mjs check          # what CI runs
```

All work happens in `telegram-patched/`, on its branch `fork/patched`, with ordinary git. `apply` refuses to discard anything there that `export` has not saved.

- **Add a patch:** edit, commit in `telegram-patched/` with a message in the shape below, then `export`.
- **Change a patch:** edit, then `git -C telegram-patched commit -a --fixup=<its commit>`, `git -C telegram-patched rebase -i --autosquash <pin>` and `export`. Find the commit with `git -C telegram-patched log --grep "Patch-Name: <name>"` and the pin with `status`.
- **Drop or reorder:** the same rebase, dropping or moving lines, then `export`.
- **Add a file of our own:** create it at `overlay/<path inside upstream>`, then `apply`. It can't replace an upstream file.
- **Edit an overlay file:** in `overlay/` or in `telegram-patched/`, not both; `export` syncs them.

## What a patch says

What changes for the user, the problem it fixes, and why it has to edit upstream's file. That is what you need when it stops applying a year later. Two trailers name the file; `export` refuses a commit without them or without a body:

```
Add a Map Provider row to the privacy settings

<why, as above>

Patch-Topic: maps
Patch-Name: map-provider-setting
```

## Keep updates easy

- Put the logic in an `overlay/` class and patch in only the line that calls it.
- Never reformat, rename or move upstream's code.
- Strings go in `overlay/TMessagesProj/src/main/res/values/strings_fork.xml`, never in upstream's `strings.xml`.
- When upstream starts doing the same thing, drop the patch. One taken from an upstream pull request names it, so look there first when it stops applying.

## Topics

- `android-auto/`: messages, media and sound in the car.
- `build/`: how the app is built.
- `maps/`: the choice of map engine.
- `battery/`: less work in the background.
- `calls/`: voice and video calls.
- `notifications/`: what notifications show and do.
- `playback/`: music, voice messages and videos.
- `privacy/`: what others can see on the phone.
- `sharing/`: sending photos and files.
- `sync/`: the connection and the chat list.
- `private-zones/`: places where the live location is not shared. After an update, `git -C telegram-patched grep -n "new TLRPC.TL_inputMediaGeoLive()"` should show no new place that sends one.
