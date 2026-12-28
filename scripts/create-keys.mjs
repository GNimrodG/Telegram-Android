#!/usr/bin/env node
/**
 * Creates the two keys for publishing the app, once: one signs the app, one signs the F-Droid
 * repository. Needs `keytool`, which comes with Java.
 *
 *   node scripts/create-keys.mjs [folder]        default: telegram-fork-keys in your home folder
 *
 * Writes app.p12, fdroid.p12 and secrets.env, which holds both with their passwords in the form
 * that `gh secret set -f` reads. Back the folder up and keep it private: without app.p12 nobody
 * can update an installed app, and without fdroid.p12 everyone has to add the repository again.
 */
import { spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, isAbsolute, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const dir = resolve(process.argv[2] ?? join(homedir(), 'telegram-fork-keys'));

function fail(message) {
    console.error(`create-keys: ${message}`);
    process.exit(1);
}

function keytool(args, password) {
    const run = spawnSync('keytool', args, { encoding: 'utf8', env: { ...process.env, KEY_PASSWORD: password } });
    if (run.error) {
        fail(`could not run keytool (${run.error.code}); install Java or add it to the PATH`);
    }
    if (run.status !== 0) {
        fail(`keytool failed:\n${run.stdout}${run.stderr}`);
    }
    return run.stdout;
}

const fromRoot = relative(root, dir);
if (!fromRoot.startsWith('..') && !isAbsolute(fromRoot)) {
    fail('choose a folder outside this repository, so the keys cannot be committed');
}
if (existsSync(dir)) {
    fail(`${dir} already exists. New keys would not match an app that is already published.`);
}
mkdirSync(dir, { recursive: true, mode: 0o700 });

const secrets = [];
for (const [name, prefix, owner] of [
    ['app', 'SIGNING', 'CN=Unofficial Telegram fork'],
    ['fdroid', 'FDROID', 'CN=Unofficial Telegram fork F-Droid repository']
]) {
    const file = join(dir, `${name}.p12`);
    const password = randomBytes(24).toString('hex');
    const store = ['-keystore', file, '-storetype', 'PKCS12', '-storepass:env', 'KEY_PASSWORD', '-alias', name];
    keytool(
        ['-genkeypair', ...store, '-keyalg', 'RSA', '-keysize', '4096', '-validity', '20000', '-dname', owner],
        password
    );
    secrets.push(`${prefix}_KEYSTORE=${readFileSync(file).toString('base64')}`, `${prefix}_PASSWORD=${password}`);
    if (name === 'app') {
        const sha1 = /SHA1: ([0-9A-F:]+)/.exec(keytool(['-list', '-v', ...store], password))?.[1];
        console.log(`SHA-1 of the app's certificate, for a Google Maps key's restriction:\n  ${sha1}\n`);
    }
}
writeFileSync(join(dir, 'secrets.env'), `${secrets.join('\n')}\n`, { mode: 0o600 });
console.log(`The keys are in ${dir}. Back that folder up and keep it private.`);
