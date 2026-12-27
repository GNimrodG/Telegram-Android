# Rules for changing this repository

A patch-based fork of Telegram for Android. Read [README.md](README.md) for the layout and [patches/README.md](patches/README.md) before changing code.

- Never edit or commit in `telegram/`; it is upstream, pinned.
- Upstream paths in the docs are inside `telegram-patched/`, which is generated: a change there is lost unless `node scripts/patches.mjs export` saves it to `patches/` or `overlay/`.
- Prefer a new file in `overlay/` plus a one-line patch over a large patch. Before editing an upstream file, run `node scripts/patches.mjs which <path>`.
- Before committing, `node scripts/patches.mjs check` must pass. It rebuilds `telegram-patched/` and discards unsaved work there, so `export` first.
- This repository is public: API credentials belong in a git-ignored `*.env` file, never in a patch.
