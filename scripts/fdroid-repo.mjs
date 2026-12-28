#!/usr/bin/env node
/**
 * Builds the website with the F-Droid repository: the new APK, the newest ones that are published
 * already, and the signed index. Needs Docker.
 *
 *   node scripts/fdroid-repo.mjs <apk> <version code> <address of the website> <output folder>
 *
 * Reads the repository's key from the environment: FDROID_KEYSTORE is the path of fdroid.p12 from
 * scripts/create-keys.mjs and FDROID_PASSWORD its password.
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const APP = 'org.telegram.messenger.beta';
// GitHub Pages allows 1 GB, and an APK is about 100 MB.
const KEEP = 4;
const IMAGE =
    'registry.gitlab.com/fdroid/docker-executable-fdroidserver@sha256:85d1f70680891945b4be08b235cc208d967fb54d29c970229522fc99a2c53b23';

const source = join(resolve(dirname(fileURLToPath(import.meta.url)), '..'), 'fdroid');

function fail(message) {
    console.error(`fdroid-repo: ${message}`);
    process.exit(1);
}

/** The published APKs, newest first; none when nothing is published yet. */
async function published(repoUrl) {
    const res = await fetch(`${repoUrl}/index-v2.json`, { cache: 'no-store' });
    if (res.status === 404) {
        return [];
    }
    if (!res.ok) {
        fail(`${res.url} answered ${res.status}; not publishing, because that would drop the older versions`);
    }
    const versions = Object.values((await res.json()).packages?.[APP]?.versions ?? {});
    return versions
        .map((v) => ({ code: v.manifest.versionCode, sha256: v.file.sha256, name: v.file.name }))
        .toSorted((a, b) => b.code - a.code);
}

const [apk, codeText, siteUrl, outArg] = process.argv.slice(2);
const { FDROID_KEYSTORE: keystore, FDROID_PASSWORD: password } = process.env;
if (!outArg || !/^\d+$/.test(codeText) || !/^https?:\/\//.test(siteUrl)) {
    fail('usage: fdroid-repo.mjs <apk> <version code> <address of the website> <output folder>');
}
if (!keystore || !existsSync(keystore) || !password) {
    fail('FDROID_KEYSTORE (a file) and FDROID_PASSWORD must be set');
}
const code = Number(codeText);
const out = resolve(outArg);
if (existsSync(out)) {
    fail(`${out} already exists`);
}
const repoUrl = `${siteUrl.endsWith('/') ? siteUrl.slice(0, -1) : siteUrl}/fdroid/repo`;
const work = join(out, 'fdroid');
const repo = join(work, 'repo');
mkdirSync(repo, { recursive: true });

copyFileSync(apk, join(repo, `${APP}_${code}.apk`));
const older = (await published(repoUrl)).filter((v) => v.code !== code).slice(0, KEEP - 1);
for (const v of older) {
    const res = await fetch(`${repoUrl}${v.name}`);
    if (!res.ok) {
        fail(`${res.url} answered ${res.status}`);
    }
    const bytes = Buffer.from(await res.arrayBuffer());
    if (createHash('sha256').update(bytes).digest('hex') !== v.sha256) {
        fail(`${res.url} is not the file that the index describes`);
    }
    writeFileSync(join(repo, `${APP}_${v.code}.apk`), bytes);
    console.log(`Kept version ${v.code}`);
}

cpSync(join(source, 'metadata'), join(work, 'metadata'), { recursive: true });
mkdirSync(join(repo, 'icons'));
copyFileSync(join(source, 'icon.png'), join(repo, 'icons', 'icon.png'));
const appImages = join(work, 'metadata', APP, 'en-US', 'images');
mkdirSync(appImages, { recursive: true });
copyFileSync(join(source, 'icon.png'), join(appImages, 'icon.png'));
copyFileSync(keystore, join(work, 'fdroid.p12'));
writeFileSync(
    join(work, 'config.yml'),
    `repo_url: ${repoUrl}
repo_name: Unofficial Telegram
repo_description: An unofficial personal fork of Telegram for Android. Not affiliated with or endorsed by Telegram.
repo_icon: icon.png
archive_older: 0
keystore: fdroid.p12
repo_keyalias: fdroid
keystorepass: {env: FDROID_PASSWORD}
keypass: {env: FDROID_PASSWORD}
`
);
chmodSync(join(work, 'config.yml'), 0o600);

// As root, because the image keeps fdroidserver in a folder that other users cannot open.
const run = spawnSync(
    'docker',
    [
        'run',
        '--rm',
        '--volume',
        `${work}:/repo`,
        '--env=HOME=/tmp',
        '--env=FDROID_PASSWORD',
        // The image's fdroidserver is a git checkout of another user, which git refuses to read.
        '--env=GIT_CONFIG_COUNT=1',
        '--env=GIT_CONFIG_KEY_0=safe.directory',
        '--env=GIT_CONFIG_VALUE_0=*',
        IMAGE,
        'update'
    ],
    { stdio: 'inherit' }
);
if (process.getuid) {
    const owner = `${process.getuid()}:${process.getgid()}`;
    spawnSync(
        'docker',
        ['run', '--rm', '--volume', `${work}:/repo`, '--entrypoint', 'chown', IMAGE, '-R', owner, '/repo'],
        { stdio: 'inherit' }
    );
}
// Only repo/ is for the public: the rest holds the key.
for (const name of ['fdroid.p12', 'config.yml', 'metadata', 'tmp', 'srclibs', 'archive', 'stats']) {
    rmSync(join(work, name), { recursive: true, force: true });
}
if (run.status !== 0 || !existsSync(join(repo, 'entry.jar'))) {
    fail('fdroid update failed');
}
// For old F-Droid clients fdroidserver takes the icon out of the APK, where it finds upstream's logo.
for (const folder of readdirSync(repo).filter((f) => f.startsWith('icons'))) {
    for (const icon of readdirSync(join(repo, folder))) {
        copyFileSync(join(source, 'icon.png'), join(repo, folder, icon));
    }
}
writeFileSync(
    join(out, 'index.html'),
    '<!doctype html><meta charset="utf-8"><title>Unofficial Telegram</title>' +
        '<meta http-equiv="refresh" content="0; url=fdroid/repo/"><a href="fdroid/repo/">F-Droid repository</a>\n'
);
console.log(`Published versions: ${[code, ...older.map((v) => v.code)].join(', ')}`);
