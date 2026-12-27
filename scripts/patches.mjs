#!/usr/bin/env node
/**
 * The fork's patch queue on top of upstream Telegram for Android (see patches/README.md).
 *
 * `telegram/` is upstream, pinned by the submodule gitlink and never edited.
 * `patches/series` lists the fork's edits to upstream files, one labelled
 * `git format-patch` file each; `overlay/` holds the fork's own files that must sit
 * inside upstream's tree. `apply` builds the tree the app is built from, a git
 * worktree of the submodule that this repository ignores:
 *
 *     telegram-patched/ on branch fork/patched = the pin, one commit per patch (git am -3),
 *                                                plus overlay/ copied in as untracked files
 *
 * Commands (node scripts/patches.mjs <command>):
 *
 * apply [--force]   Rebuild telegram-patched/ from the pin, the patches and the overlay. Refuses
 *                   to discard work there that `export` has not saved, unless --force.
 * apply --resume    Finish an `apply` that stopped on a conflict, after
 *                   `git -C telegram-patched am --continue` has applied the rest.
 * export            Write the commits on fork/patched back to patches/, overlay copies edited
 *                   in telegram-patched/ back to overlay/, and overlay/ edits into telegram-patched/.
 * bump [<ref>]      Move the pin to an upstream commit (default origin/master), then apply.
 * check             CI: the pin is an upstream commit, the queue applies cleanly,
 *                   and exporting it reproduces patches/ byte for byte.
 * libs              Check out upstream's own submodules in telegram-patched/ (needed to compile).
 * which <path>      The patches that touch an upstream path.
 * status            Pin, branch, and whether telegram-patched/ is up to date with the queue.
 * stale             Exit 1 (with a hint) when telegram-patched/ is not up to date; for build scripts.
 *
 * Every patch commit carries two trailers, which name its file:
 *
 *     Patch-Topic: <folder under patches/>
 *     Patch-Name:  <file name without .patch>
 *
 * Adapted from scripts/vrcx-patches.mts in https://github.com/matty/VRCX-Headless, which is
 * under the MIT License, Copyright (c) 2019-2026 pypy and individual contributors:
 * the full text is in scripts/patches.LICENSE.
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
    copyFileSync,
    existsSync,
    mkdirSync,
    mkdtempSync,
    readdirSync,
    readFileSync,
    rmSync,
    writeFileSync
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const sub = join(root, 'telegram');
const tree = join(root, 'telegram-patched');
const patchesDir = join(root, 'patches');
const overlayDir = join(root, 'overlay');
const seriesFile = join(patchesDir, 'series');
const BRANCH = 'fork/patched';
const UPSTREAM_URL = 'https://github.com/TelegramMessenger/Telegram-Android.git';
const UPSTREAM_BRANCH = 'master';

// Patch commits get a fixed identity and date, so `export` output depends only
// on content and a re-export of an unchanged patch is byte-identical.
const IDENTITY = {
    GIT_AUTHOR_NAME: 'Telegram fork',
    GIT_AUTHOR_EMAIL: 'patches@fork.invalid',
    GIT_AUTHOR_DATE: '2026-12-09T00:00:00Z',
    GIT_COMMITTER_NAME: 'Telegram fork',
    GIT_COMMITTER_EMAIL: 'patches@fork.invalid',
    GIT_COMMITTER_DATE: '2026-12-09T00:00:00Z'
};
// Pinned so the output doesn't depend on anyone's git config.
const GIT_CONFIG = [
    '-c',
    'core.autocrlf=false',
    '-c',
    'core.longpaths=true',
    '-c',
    'diff.algorithm=myers',
    '-c',
    'diff.noprefix=false',
    '-c',
    'diff.mnemonicPrefix=false',
    '-c',
    'diff.renames=false',
    '-c',
    'format.signature=',
    '-c',
    'format.coverLetter=false',
    '-c',
    'am.threeWay=true',
    '-c',
    'am.keepcr=false',
    '-c',
    'commit.gpgSign=false'
];

class Fail extends Error {}

function git(
    cwd,
    args,
    { env, allowFail = false } = {}
) {
    const res = spawnSync('git', [...GIT_CONFIG, ...args], {
        cwd,
        env: { ...process.env, ...env },
        maxBuffer: 1 << 28,
        encoding: 'buffer'
    });
    if (res.status !== 0 && !allowFail) {
        throw new Fail(`git ${args.join(' ')} failed:\n${res.stderr.toString()}${res.stdout.toString()}`);
    }
    return { ok: res.status === 0, out: res.stdout.toString(), err: res.stderr.toString(), buf: res.stdout };
}
/** Runs git with its progress on screen, for the slow downloads. */
function gitLive(cwd, args) {
    if (spawnSync('git', [...GIT_CONFIG, ...args], { cwd, stdio: 'inherit' }).status !== 0) {
        throw new Fail(`git ${args.join(' ')} failed`);
    }
}
const sg = (args, opts) => git(sub, args, opts).out.trim();
const tg = (args, opts) => git(tree, args, opts).out.trim();
const rg = (args, opts) => git(root, args, opts).out.trim();

function toPosix(p) {
    return p.split(sep).join('/');
}

function walk(dir) {
    if (!existsSync(dir)) {
        return [];
    }
    const out = [];
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
        const full = join(dir, entry.name);
        if (entry.isDirectory()) {
            out.push(...walk(full));
        } else {
            out.push(full);
        }
    }
    return out;
}

/** The pinned upstream commit: the gitlink in this repository's index. */
function pin() {
    const line = rg(['ls-files', '--stage', '--', 'telegram']);
    const m = /^160000 ([0-9a-f]{40}) /.exec(line);
    if (!m) {
        throw new Fail('telegram is not a submodule in the index');
    }
    return m[1];
}

function ensureSubmodule(pinSha) {
    if (!existsSync(join(sub, '.git'))) {
        console.log('Initialising the telegram submodule…');
        gitLive(root, ['submodule', 'update', '--init', '--filter=blob:none', '--', 'telegram']);
    }
    if (!git(sub, ['cat-file', '-e', `${pinSha}^{commit}`], { allowFail: true }).ok) {
        console.log(`Fetching the pinned commit ${pinSha.slice(0, 12)}…`);
        git(sub, ['fetch', '--quiet', 'origin', pinSha]);
    }
}

function hasTree() {
    return existsSync(join(tree, '.git'));
}

/** Adds telegram-patched/, a worktree of the submodule, when it isn't there. */
function ensureTree(pinSha) {
    if (hasTree()) {
        return;
    }
    if (existsSync(tree) && readdirSync(tree).length) {
        throw new Fail('telegram-patched/ exists but is not a git worktree; move it out of the way and run this again.');
    }
    // A telegram-patched/ deleted by hand stays registered until it is pruned.
    git(sub, ['worktree', 'prune']);
    // On fork/patched when there is one, so commits it holds that patches/ doesn't are still guarded.
    const applied = git(sub, ['rev-parse', '--verify', '--quiet', BRANCH], { allowFail: true }).ok;
    git(sub, ['worktree', 'add', '--quiet', ...(applied ? [tree, BRANCH] : ['--detach', tree, pinSha])]);
}

/** Leaves telegram/ checked out at the pin, with nothing of the fork's in it. */
function resetSubmodule(pinSha, force) {
    if (sg(['rev-parse', 'HEAD']) === pinSha) {
        return;
    }
    if (!force && trackedChanges(sub)) {
        throw new Fail(
            'telegram/ has uncommitted changes; the fork is edited in telegram-patched/. Move them there, or discard them with patches.mjs apply --force.'
        );
    }
    git(sub, ['checkout', '--quiet', '--force', '--detach', pinSha]);
}

function readSeries() {
    if (!existsSync(seriesFile)) {
        return [];
    }
    const series = readFileSync(seriesFile, 'utf8')
        .split('\n')
        .map((l) => l.trim())
        .filter((l) => l && !l.startsWith('#'));
    const repeated = series.find((p, i) => series.indexOf(p) !== i);
    if (repeated) {
        throw new Fail(`patches/series lists ${repeated} twice (a merge can do that); remove one.`);
    }
    return series;
}

function overlayFiles() {
    return walk(overlayDir).map((f) => toPosix(relative(overlayDir, f)));
}

function stampPath() {
    return resolve(tree, tg(['rev-parse', '--git-path', 'fork-applied']));
}

/**
 * What each overlay file held when it was last copied between overlay/ and
 * telegram-patched/, so `export` and `apply` can tell which side has been edited since.
 */
function overlayRecordPath(dir = tree) {
    return resolve(dir, git(dir, ['rev-parse', '--git-path', 'fork-overlay.json']).out.trim());
}

function readOverlayRecord(dir = tree) {
    try {
        return JSON.parse(readFileSync(overlayRecordPath(dir), 'utf8'));
    } catch {
        return {};
    }
}

function writeOverlayRecord(record) {
    const sorted = Object.fromEntries(Object.entries(record).toSorted(([a], [b]) => byCodeUnits(a, b)));
    writeFileSync(overlayRecordPath(), `${JSON.stringify(sorted, null, 4)}\n`);
}

/**
 * The commit `apply` or `export` last left on fork/patched. While the branch is
 * still there, patches/ held every commit on it, however patches/ has changed
 * since (another git branch checked out, say).
 */
function builtPath(dir = tree) {
    return resolve(dir, git(dir, ['rev-parse', '--git-path', 'fork-built']).out.trim());
}

function readBuilt(dir = tree) {
    try {
        return readFileSync(builtPath(dir), 'utf8').trim();
    } catch {
        return '';
    }
}

function writeBuilt() {
    writeFileSync(builtPath(), `${tg(['rev-parse', 'HEAD'])}\n`);
}

function fileHash(path) {
    return createHash('sha256').update(readFileSync(path)).digest('hex');
}

/**
 * Which side of an overlay file changed since it was copied in: `same` (the two
 * copies match), `overlay` (only overlay/), `patched` (only the telegram-patched/ copy), `both`,
 * or `unknown` when nothing records what was copied in (an older apply).
 */
function overlayChange(f, record, dir = tree) {
    const overlayHash = fileHash(join(overlayDir, f));
    const copyHash = fileHash(join(dir, f));
    if (overlayHash === copyHash) {
        return 'same';
    }
    const recorded = record[f];
    if (!recorded) {
        return 'unknown';
    }
    if (copyHash === recorded) {
        return 'overlay';
    }
    return overlayHash === recorded ? 'patched' : 'both';
}

/** The order `sort()` gives strings by default, written out. */
function byCodeUnits(a, b) {
    return a < b ? -1 : a > b ? 1 : 0;
}

/** A hash of everything `apply` builds from. */
function inputsHash(pinSha) {
    const h = createHash('sha256');
    h.update(`pin ${pinSha}\n`);
    // Only what apply reads: the series and the patches, not README.md.
    for (const f of walk(patchesDir)
        .filter((p) => p.endsWith('.patch') || p === seriesFile)
        .toSorted(byCodeUnits)) {
        h.update(`patch ${toPosix(relative(patchesDir, f))}\n`).update(readFileSync(f));
    }
    for (const f of overlayFiles().toSorted(byCodeUnits)) {
        h.update(`overlay ${f}\n`).update(readFileSync(join(overlayDir, f)));
    }
    return h.digest('hex');
}

function amInProgress() {
    return existsSync(resolve(tree, tg(['rev-parse', '--git-path', 'rebase-apply'])));
}

/**
 * Untracked files in telegram-patched/ that are not overlay copies (ignored files
 * excluded). A copy of a file overlay/ no longer has is not one while it still
 * holds what was copied in: it came from the overlay of another git branch.
 */
function strayFiles(dir = tree) {
    const overlay = new Set(overlayFiles());
    const record = readOverlayRecord(dir);
    return git(dir, ['ls-files', '--others', '--exclude-standard'])
        .out.trim()
        .split('\n')
        // "dir/" is a nested repository: a library upstream has since dropped or moved.
        .filter((f) => f && !f.endsWith('/') && !overlay.has(f) && !(record[f] && fileHash(join(dir, f)) === record[f]));
}

/** Edits to upstream's files. Its submodules don't count: they lag behind after a bump, until `libs`. */
function trackedChanges(dir = tree) {
    return git(dir, ['status', '--porcelain', '--untracked-files=no', '--ignore-submodules=all']).out.trim();
}

// ── apply ──────────────────────────────────────────────────────────────

function apply({ force = false, resume = false } = {}) {
    const pinSha = pin();
    ensureSubmodule(pinSha);
    resetSubmodule(pinSha, force);
    ensureTree(pinSha);
    if (resume) {
        if (amInProgress()) {
            throw new Fail(
                'git am is still in progress: resolve, `git -C telegram-patched add` the files, then `git -C telegram-patched am --continue`.'
            );
        }
    } else {
        if (amInProgress()) {
            if (!force) {
                throw new Fail(
                    'A previous apply stopped on a conflict. Finish it (`git -C telegram-patched am --continue`, then `patches.mjs apply --resume`) or start over with `patches.mjs apply --force`.'
                );
            }
            git(tree, ['am', '--abort'], { allowFail: true });
        }
        if (!force) {
            guardUnsavedWork(pinSha);
        }
        // Before touching the tree: emptied by a failed apply, it would make `export` delete every patch.
        const series = readSeries();
        const files = series.map((p) => join(patchesDir, ...p.split('/')));
        const missing = files.find((f) => !existsSync(f));
        if (missing) {
            throw new Fail(`patches/series lists a missing file: ${toPosix(relative(root, missing))}`);
        }
        git(tree, ['checkout', '--quiet', '--force', '-B', BRANCH, pinSha]);
        // Commits made in telegram-patched/ become patches, so they take the patches' identity
        // (export rewrites it anyway); this also spares a per-repository identity.
        git(tree, ['config', 'user.name', IDENTITY.GIT_AUTHOR_NAME]);
        git(tree, ['config', 'user.email', IDENTITY.GIT_AUTHOR_EMAIL]);
        // Git run by hand in there must write the same bytes as this script does, or on
        // Windows its CRLF files would look like edits.
        git(tree, ['config', 'core.autocrlf', 'false']);
        git(tree, ['config', 'core.longpaths', 'true']);
        removeOverlayCopies();
        if (series.length) {
            const res = git(tree, ['am', '--quiet', '--3way', '--committer-date-is-author-date', ...files], {
                env: IDENTITY,
                allowFail: true
            });
            if (!res.ok) {
                reportConflict(series, res);
                process.exitCode = 1;
                return false;
            }
        }
    }
    copyOverlay();
    writeFileSync(stampPath(), `${inputsHash(pinSha)}\n`);
    writeBuilt();
    const count = Number(tg(['rev-list', '--count', `${pinSha}..HEAD`]));
    console.log(
        `telegram-patched/ is upstream ${pinSha.slice(0, 12)} + ${count} patches + ${overlayFiles().length} overlay files.`
    );
    return true;
}

function reportConflict(series, res) {
    const applied = Number(tg(['rev-list', '--count', `${pin()}..HEAD`]));
    const failed = series[applied] ?? '(unknown)';
    console.error(`
Patch ${applied + 1}/${series.length} does not apply: patches/${failed}

${res.err.trim()}

Resolve it inside telegram-patched/ (its commit message says what the patch is for), then:
    git -C telegram-patched add <files>
    git -C telegram-patched am --continue          # applies the remaining patches
    node scripts/patches.mjs apply --resume       # copies the overlay
    node scripts/patches.mjs export               # writes the resolved patch back
To drop the patch instead: git -C telegram-patched am --skip.
To give up: node scripts/patches.mjs apply --force (after a bump, first \`git reset telegram\` for the old pin).`);
}

/** Refuse to throw away commits or edits in telegram-patched/ that patches/ and overlay/ don't hold yet. */
function guardUnsavedWork(pinSha, dir = tree) {
    if (!git(dir, ['rev-parse', '--verify', '--quiet', BRANCH], { allowFail: true }).ok) {
        return; // never applied: nothing of ours in there
    }
    const head = git(dir, ['rev-parse', 'HEAD']).out.trim();
    const branchHead = git(dir, ['rev-parse', BRANCH]).out.trim();
    const problems = [];
    const name = `${toPosix(relative(root, dir))}/`;
    if (head !== branchHead) {
        problems.push(`${name} is not on ${BRANCH}`);
    }
    if (trackedChanges(dir)) {
        problems.push(`${name} has uncommitted changes to upstream files`);
    }
    const stray = strayFiles(dir);
    if (stray.length) {
        problems.push(
            `${name} has new files that are not in overlay/: ${stray.slice(0, 5).join(', ')}${stray.length > 5 ? ', …' : ''}`
        );
    }
    const record = readOverlayRecord(dir);
    for (const f of overlayFiles()) {
        if (!existsSync(join(dir, f))) {
            continue;
        }
        // An edit made only in overlay/ is what apply copies in; only an edit to
        // the telegram-patched/ copy would be lost.
        const change = overlayChange(f, record, dir);
        if (change === 'both') {
            problems.push(`${name}${f} and overlay/${f} were both edited; keep one edit and make the other side match`);
            break;
        }
        if (change === 'patched' || change === 'unknown') {
            problems.push(`${name}${f} was edited (export copies it back to overlay/)`);
            break;
        }
    }
    if (!problems.length && git(dir, ['rev-parse', 'HEAD']).out.trim() === readBuilt(dir)) {
        return; // nothing committed since apply or export
    }
    if (!problems.length && git(dir, ['merge-base', '--is-ancestor', pinSha, 'HEAD'], { allowFail: true }).ok) {
        const tmp = mkdtempSync(join(tmpdir(), 'fork-patches-'));
        try {
            const exported = exportPatches(pinSha, tmp, dir);
            if (!sameTree(tmp, patchesDir, exported)) {
                problems.push(`commits on ${BRANCH} differ from patches/ (run patches.mjs export to keep them)`);
            }
        } catch (err) {
            problems.push(err.message);
        } finally {
            rmSync(tmp, { recursive: true, force: true });
        }
    } else if (!problems.length) {
        problems.push(`${BRANCH} is not based on the pin`);
    }
    if (problems.length) {
        throw new Fail(
            `Not rebuilding ${name}, it holds work that would be lost:\n  - ${problems.join('\n  - ')}\nRun patches.mjs export first, or patches.mjs apply --force to discard it.`
        );
    }
}

/** Removes the overlay copies, including those of files overlay/ no longer has. */
function removeOverlayCopies(dir = tree) {
    const tracked = new Set(git(dir, ['ls-files']).out.split('\n'));
    for (const f of new Set([...overlayFiles(), ...Object.keys(readOverlayRecord(dir))])) {
        if (!tracked.has(f)) {
            rmSync(join(dir, f), { force: true });
        }
    }
}

function copyOverlay() {
    const tracked = new Set(tg(['ls-files']).split('\n'));
    const record = {};
    for (const f of overlayFiles()) {
        if (tracked.has(f)) {
            throw new Fail(`overlay/${f} would replace an upstream file; change upstream files with a patch.`);
        }
        const dest = join(tree, f);
        mkdirSync(dirname(dest), { recursive: true });
        copyFileSync(join(overlayDir, f), dest);
        record[f] = fileHash(dest);
    }
    writeOverlayRecord(record);
}

// ── export ─────────────────────────────────────────────────────────────

function trailer(commit, key, dir = tree) {
    return git(dir, ['log', '-1', `--format=%(trailers:key=${key},valueonly,separator=%x2C)`, commit]).out.trim();
}

/**
 * Writes one .patch per commit in pin..HEAD into outDir (topic/name.patch) and
 * returns the series. Throws on commits without trailers or body.
 */
function exportPatches(pinSha, outDir, dir = tree) {
    const commits = git(dir, ['rev-list', '--reverse', `${pinSha}..HEAD`])
        .out.trim()
        .split('\n')
        .filter(Boolean);
    const series = [];
    const seen = new Map();
    const problems = [];
    for (const c of commits) {
        const subject = git(dir, ['log', '-1', '--format=%s', c]).out.trim();
        const topic = trailer(c, 'Patch-Topic', dir);
        const name = trailer(c, 'Patch-Name', dir);
        const body = git(dir, ['log', '-1', '--format=%b', c])
            .out.trim()
            .split('\n')
            .filter((l) => !/^Patch-(Topic|Name):/.test(l))
            .join('\n')
            .trim();
        const label = `${c.slice(0, 10)} "${subject}"`;
        if (!/^[a-z0-9][a-z0-9-]*$/.test(topic) || !/^[a-z0-9][a-z0-9-]*$/.test(name)) {
            problems.push(
                `${label}: needs Patch-Topic and Patch-Name trailers (lowercase, a-z0-9-), e.g.\n      git -C telegram-patched commit --amend --trailer "Patch-Topic: maps" --trailer "Patch-Name: my-change"`
            );
            continue;
        }
        if (!body) {
            problems.push(
                `${label}: the commit message needs a body saying what the patch changes and why`
            );
        }
        const rel = `${topic}/${name}.patch`;
        if (seen.has(rel)) {
            problems.push(`${label}: Patch-Name ${rel} is already used by ${seen.get(rel)}`);
        }
        seen.set(rel, label);
        if (git(dir, ['diff-tree', '--quiet', '--no-commit-id', '-r', `${c}^`, c], { allowFail: true }).ok) {
            problems.push(`${label}: the commit changes nothing`);
        }
        const patch = git(dir, [
            'format-patch',
            '-1',
            c,
            '--stdout',
            '--zero-commit',
            '--no-signature',
            '--no-numbered',
            '--full-index',
            '--no-renames',
            '--keep-subject',
            '--encoding=UTF-8'
        ]).buf.toString('utf8');
        const normalised = patch
            .replace(/^From: .*$/m, `From: ${IDENTITY.GIT_AUTHOR_NAME} <${IDENTITY.GIT_AUTHOR_EMAIL}>`)
            .replace(/^Date: .*$/m, 'Date: Wed, 9 Dec 2026 00:00:00 +0000');
        mkdirSync(join(outDir, topic), { recursive: true });
        writeFileSync(join(outDir, topic, `${name}.patch`), normalised);
        series.push(rel);
    }
    if (problems.length) {
        throw new Fail(`Can't export:\n  - ${problems.join('\n  - ')}`);
    }
    writeFileSync(join(outDir, 'series'), seriesText(series));
    return series;
}

function seriesText(series) {
    return `# Apply order of the fork's patches on top of the telegram submodule (scripts/patches.mjs).
# Written by \`node scripts/patches.mjs export\`; to reorder, reorder the commits in telegram-patched/ and export.
${series.join('\n')}
`;
}

/** Whether every .patch and series in a equals b's, and b has no other .patch files. */
function sameTree(a, b, series) {
    const files = new Set([...series, 'series']);
    for (const f of files) {
        const fa = join(a, ...f.split('/'));
        const fb = join(b, ...f.split('/'));
        if (!existsSync(fb) || !readFileSync(fa).equals(readFileSync(fb))) {
            return false;
        }
    }
    return walk(b)
        .map((f) => toPosix(relative(b, f)))
        .filter((f) => f.endsWith('.patch'))
        .every((f) => files.has(f));
}

function exportCommand() {
    const pinSha = pin();
    if (amInProgress()) {
        throw new Fail('git am is in progress in telegram-patched/: finish it first (see patches.mjs apply).');
    }
    if (tg(['rev-parse', '--abbrev-ref', 'HEAD']) !== BRANCH) {
        throw new Fail(`telegram-patched/ is not on ${BRANCH}; check it out (or run patches.mjs apply) first.`);
    }
    if (!git(tree, ['merge-base', '--is-ancestor', pinSha, 'HEAD'], { allowFail: true }).ok) {
        throw new Fail(`${BRANCH} is not based on the pin ${pinSha.slice(0, 12)}.`);
    }
    if (trackedChanges()) {
        throw new Fail(
            `telegram-patched/ has uncommitted changes to upstream files. Commit them into a patch first:\n${trackedChanges()}`
        );
    }
    const stray = strayFiles();
    if (stray.length) {
        throw new Fail(
            `New files in telegram-patched/ that are not in overlay/. Fork-owned files go in overlay/<same path>:\n  ${stray.join('\n  ')}`
        );
    }
    // Overlay copies edited in telegram-patched/ go back to overlay/; edits made in overlay/
    // since the apply go the other way, so neither side's edit is lost.
    const record = readOverlayRecord();
    const toOverlay = [];
    const toPatched = [];
    const conflicts = [];
    let recordChanged = false;
    for (const f of overlayFiles()) {
        if (!existsSync(join(tree, f))) {
            console.warn(`telegram-patched/${f} is missing; overlay/${f} is unchanged (delete it there to remove it).`);
            continue;
        }
        const change = overlayChange(f, record);
        if (change === 'same') {
            // Matching copies (say, a conflict resolved by hand) are the new
            // baseline, or the next edit to either side would look like both.
            const hash = fileHash(join(tree, f));
            if (record[f] !== hash) {
                record[f] = hash;
                recordChanged = true;
            }
        } else if (change === 'both') {
            conflicts.push(f);
        } else if (change === 'overlay') {
            toPatched.push(f);
        } else {
            toOverlay.push(f);
        }
    }
    if (conflicts.length) {
        throw new Fail(
            `Both overlay/ and telegram-patched/ hold edits to these files since patches.mjs apply, so exporting would lose one:\n  ${conflicts.join('\n  ')}\nKeep one edit and make the other side match it, then export again.`
        );
    }
    for (const f of toOverlay) {
        copyFileSync(join(tree, f), join(overlayDir, f));
        record[f] = fileHash(join(overlayDir, f));
        console.log(`overlay/${f} updated from telegram-patched/`);
    }
    for (const f of toPatched) {
        copyFileSync(join(overlayDir, f), join(tree, f));
        record[f] = fileHash(join(tree, f));
        console.log(`telegram-patched/${f} updated from overlay/`);
    }
    if (recordChanged || toOverlay.length || toPatched.length) {
        writeOverlayRecord(record);
    }
    const tmp = mkdtempSync(join(tmpdir(), 'fork-patches-'));
    try {
        const series = exportPatches(pinSha, tmp);
        const old = new Set(
            walk(patchesDir)
                .map((f) => toPosix(relative(patchesDir, f)))
                .filter((f) => f.endsWith('.patch'))
        );
        let changed = 0;
        for (const rel of [...series, 'series']) {
            const src = join(tmp, ...rel.split('/'));
            const dest = join(patchesDir, ...rel.split('/'));
            old.delete(rel);
            if (existsSync(dest) && readFileSync(dest).equals(readFileSync(src))) {
                continue;
            }
            mkdirSync(dirname(dest), { recursive: true });
            copyFileSync(src, dest);
            if (rel !== 'series') {
                console.log(`patches/${rel}`);
            }
            changed++;
        }
        for (const rel of old) {
            rmSync(join(patchesDir, ...rel.split('/')));
            console.log(`patches/${rel} removed`);
            changed++;
        }
        for (const dir of readdirSync(patchesDir, { withFileTypes: true })) {
            if (dir.isDirectory() && !readdirSync(join(patchesDir, dir.name)).length) {
                rmSync(join(patchesDir, dir.name), { recursive: true });
            }
        }
        writeFileSync(stampPath(), `${inputsHash(pinSha)}\n`);
        writeBuilt();
        console.log(changed ? `Exported ${series.length} patches.` : `Nothing changed (${series.length} patches).`);
    } finally {
        rmSync(tmp, { recursive: true, force: true });
    }
}

// ── bump, check, which, status ─────────────────────────────────────────

function bump(ref = `origin/${UPSTREAM_BRANCH}`) {
    ensureSubmodule(pin());
    ensureTree(pin());
    guardUnsavedWork(pin());
    git(sub, ['fetch', '--quiet', '--tags', 'origin', UPSTREAM_BRANCH]);
    const sha = sg(['rev-parse', '--verify', `${ref}^{commit}`]);
    assertUpstream(sha);
    rg(['update-index', '--cacheinfo', `160000,${sha},telegram`]);
    console.log(
        `Pinned telegram to ${sha.slice(0, 12)} (${sg(['log', '-1', '--format=%s', sha])}). Commit the gitlink with the resolved patches.`
    );
    return apply({ force: true });
}

function assertUpstream(sha) {
    const remote = sg(['remote', 'get-url', 'origin']);
    if (remote.replace(/\.git$/, '') !== UPSTREAM_URL.replace(/\.git$/, '')) {
        throw new Fail(`telegram/'s origin is ${remote}, not ${UPSTREAM_URL}`);
    }
    git(sub, ['fetch', '--quiet', 'origin', UPSTREAM_BRANCH]);
    if (!git(sub, ['merge-base', '--is-ancestor', sha, 'FETCH_HEAD'], { allowFail: true }).ok) {
        throw new Fail(
            `${sha.slice(0, 12)} is not on upstream's ${UPSTREAM_BRANCH}: the pin must be an unmodified upstream commit.`
        );
    }
}

function check() {
    const pinSha = pin();
    ensureSubmodule(pinSha);
    assertUpstream(pinSha);
    if (!apply({ force: true })) {
        throw new Fail('The patch queue does not apply to the pin.');
    }
    const tmp = mkdtempSync(join(tmpdir(), 'fork-patches-'));
    try {
        const series = exportPatches(pinSha, tmp);
        if (!sameTree(tmp, patchesDir, series)) {
            const diff = spawnSync('git', ['diff', '--no-index', '--stat', patchesDir, tmp], { encoding: 'utf8' });
            throw new Fail(
                `patches/ is not what patches.mjs export writes for this queue. Run patches.mjs apply then patches.mjs export and commit the result.\n${diff.stdout}`
            );
        }
    } finally {
        rmSync(tmp, { recursive: true, force: true });
    }
    console.log('Patch queue OK: the pin is upstream, every patch applies, and patches/ is canonical.');
}

/** Upstream's own submodules, which only a build needs. Big: several GB even without history. */
function libs() {
    if (!hasTree()) {
        throw new Fail('telegram-patched/ was never prepared; run `node scripts/patches.mjs apply` first.');
    }
    gitLive(tree, ['submodule', 'sync', '--quiet', '--recursive']);
    gitLive(tree, ['submodule', 'update', '--init', '--recursive', '--depth', '1', '--jobs', '4']);
}

function which(path) {
    if (!path) {
        throw new Fail('Usage: patches.mjs which <upstream path>, e.g. TMessagesProj/build.gradle');
    }
    const want = toPosix(path).replace(/^telegram(-patched)?\//, '');
    const hits = readSeries().filter((rel) => {
        const text = readFileSync(join(patchesDir, ...rel.split('/')), 'utf8');
        return text.includes(`diff --git a/${want} b/${want}`);
    });
    console.log(hits.length ? hits.map((h) => `patches/${h}`).join('\n') : `No patch touches ${want}.`);
}

function isStale() {
    const pinSha = pin();
    if (!existsSync(join(sub, '.git'))) {
        return 'telegram/ is not checked out';
    }
    if (!hasTree()) {
        return 'telegram-patched/ was never prepared';
    }
    if (amInProgress()) {
        return 'a patches.mjs apply stopped on a conflict';
    }
    let stamp = '';
    try {
        stamp = readFileSync(stampPath(), 'utf8').trim();
    } catch {
        return 'telegram-patched/ was never prepared';
    }
    return stamp === inputsHash(pinSha)
        ? null
        : 'patches/, overlay/ or the pin changed since telegram-patched/ was prepared';
}

function status() {
    const pinSha = pin();
    console.log(`pin:     ${pinSha}`);
    console.log(`patches: ${readSeries().length}, overlay files: ${overlayFiles().length}`);
    if (hasTree()) {
        console.log(
            `telegram-patched/: ${tg(['rev-parse', '--abbrev-ref', 'HEAD'])} at ${tg(['rev-parse', '--short', 'HEAD'])}`
        );
    }
    const stale = isStale();
    console.log(stale ? `state:   out of date: ${stale} (run node scripts/patches.mjs apply)` : 'state:   up to date');
}

// ── main ───────────────────────────────────────────────────────────────

const [command, ...rest] = process.argv.slice(2);
try {
    switch (command) {
        case 'apply':
            apply({ force: rest.includes('--force'), resume: rest.includes('--resume') });
            break;
        case 'export':
            exportCommand();
            break;
        case 'bump':
            bump(rest[0]);
            break;
        case 'check':
            check();
            break;
        case 'libs':
            libs();
            break;
        case 'which':
            which(rest[0]);
            break;
        case 'status':
            status();
            break;
        case 'stale': {
            const stale = isStale();
            if (stale) {
                console.error(`telegram-patched/ is out of date: ${stale}. Run \`node scripts/patches.mjs apply\`.`);
                process.exitCode = 1;
            }
            break;
        }
        default:
            console.error(
                readFileSync(fileURLToPath(import.meta.url), 'utf8')
                    .match(/\/\*\*([\s\S]*?)\*\//)[1]
                    .replace(/^ \* ?/gm, '')
            );
            process.exitCode = command ? 2 : 0;
    }
} catch (err) {
    if (err instanceof Fail) {
        console.error(err.message);
        process.exitCode = 1;
    } else {
        throw err;
    }
}
