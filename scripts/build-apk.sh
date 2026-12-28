#!/bin/bash
# Builds the debug app (arm64) from telegram-patched/ in upstream's own Docker toolchain.
#
#   scripts/build-apk.sh [<env file>]        default: telegram-api.env in the repository root
#   scripts/build-apk.sh --no-credentials    only to see that it builds: that app cannot log in
#
# The env file holds your own credentials (git-ignored; keep it private):
#   TELEGRAM_API_ID=1234567                  from https://my.telegram.org/auth?to=apps; the published
#   TELEGRAM_API_HASH=<32 hex characters>    api_id is refused at login (API_ID_PUBLISHED_FLOOD)
#   TELEGRAM_MAPS_KEY=AIza...                optional: a Google Maps key for org.telegram.messenger.beta
#                                            and this build's signing certificate; without it only
#                                            the OpenStreetMap map works
#   GOOGLE_SERVICES_JSON=/path/google-services.json
#                                            optional: your own Firebase project's config for
#                                            org.telegram.messenger.beta. Without it no push
#                                            notifications arrive: Telegram sends them through the
#                                            project whose key you gave it at my.telegram.org
#   SIGNING_KEYSTORE=/path/app.p12           optional: your own signing key, from scripts/create-keys.mjs.
#   SIGNING_PASSWORD=...                     Makes a build to publish: not debuggable and without the
#                                            debug log. Else it is signed with upstream's public key
#   BUILD_NUMBER=12                          optional: tells builds of one upstream version apart; a
#                                            higher one is an update
# They are written into upstream's files for the build only and taken out again afterwards.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
credentials=yes
if [ "${1:-}" = --no-credentials ]; then
    credentials=no
    shift
fi
env_file=$(realpath -m "${1:-$root/telegram-api.env}")
tree="$root/telegram-patched"
image=telegram-android-build
buildvars=TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java
upstream_keystore=TMessagesProj/config/release.keystore
manifests=(TMessagesProj/config/debug/AndroidManifest.xml TMessagesProj/config/debug/AndroidManifest_SDK23.xml)
firebase_config=TMessagesProj_App/google-services.json

fail() {
    echo "build-apk: $*" >&2
    exit 1
}

if command -v node > /dev/null; then
    node "$root/scripts/patches.mjs" stale
else
    echo "build-apk: no node here, so not checking that telegram-patched/ is up to date" >&2
fi
cd "$tree" 2> /dev/null || fail "no telegram-patched/; run: node scripts/patches.mjs apply"
libs=$(git submodule status)
if grep -q '^[-+]' <<< "$libs"; then
    fail "upstream's libraries are missing or outdated; run: node scripts/patches.mjs libs"
fi
[ -z "$(git status --porcelain -- "$buildvars" "$upstream_keystore" "$firebase_config" "${manifests[@]}")" ] ||
    fail "$buildvars, $upstream_keystore, $firebase_config or a debug manifest has uncommitted changes"

gradle_env=()
if [ "$credentials" = yes ]; then
    [ -r "$env_file" ] || fail "no $env_file (see the top of this script)"
    # shellcheck source=/dev/null
    . "$env_file"
    [[ "${TELEGRAM_API_ID:-}" =~ ^[0-9]+$ ]] || fail "TELEGRAM_API_ID must be digits"
    [[ "${TELEGRAM_API_HASH:-}" =~ ^[0-9a-f]{32}$ ]] || fail "TELEGRAM_API_HASH must be 32 lowercase hex characters"
    [[ "${TELEGRAM_MAPS_KEY:-}" =~ ^(AIza[0-9A-Za-z_-]{35})?$ ]] || fail "TELEGRAM_MAPS_KEY does not look like a Google API key"
    if [ -n "${GOOGLE_SERVICES_JSON:-}" ]; then
        [ -r "$GOOGLE_SERVICES_JSON" ] || fail "no $GOOGLE_SERVICES_JSON"
        # The two files are easy to mix up, and everything in the APK is public.
        ! grep -q '"private_key"' "$GOOGLE_SERVICES_JSON" ||
            fail "GOOGLE_SERVICES_JSON is the secret service account key; that one belongs only at my.telegram.org"
        grep -qE '"package_name": *"org\.telegram\.messenger\.beta"' "$GOOGLE_SERVICES_JSON" ||
            fail "GOOGLE_SERVICES_JSON has no app org.telegram.messenger.beta"
    fi
    [[ "${BUILD_NUMBER:-0}" =~ ^[0-9]{1,4}$ ]] || fail "BUILD_NUMBER must be a number up to 9999"
    if [ -n "${SIGNING_KEYSTORE:-}" ]; then
        [ -r "$SIGNING_KEYSTORE" ] || fail "no $SIGNING_KEYSTORE"
        [ -n "${SIGNING_PASSWORD:-}" ] || fail "SIGNING_KEYSTORE needs a SIGNING_PASSWORD"
    fi

    trap 'git checkout --quiet -- "$buildvars" "$upstream_keystore" "$firebase_config" "${manifests[@]}"' EXIT

    sed -i -E \
        -e "s/(public static int APP_ID = )[0-9]+;/\1${TELEGRAM_API_ID};/" \
        -e "s/(public static String APP_HASH = \")[0-9a-f]+(\";)/\1${TELEGRAM_API_HASH}\2/" \
        "$buildvars"
    if ! grep -q "APP_ID = ${TELEGRAM_API_ID};" "$buildvars" ||
        ! grep -q "APP_HASH = \"${TELEGRAM_API_HASH}\";" "$buildvars"; then
        fail "could not set the API credentials in $buildvars (did upstream change it?)"
    fi
    if [ -n "${TELEGRAM_MAPS_KEY:-}" ]; then
        for m in "${manifests[@]}"; do
            sed -i -E "s|(android:name=\"com.google.android.maps.v2.API_KEY\" android:value=\")[^\"]*\"|\1${TELEGRAM_MAPS_KEY}\"|" "$m"
            grep -q "maps.v2.API_KEY\" android:value=\"${TELEGRAM_MAPS_KEY}\"" "$m" ||
                fail "could not set the Google Maps key in $m (did upstream change it?)"
        done
    fi
    if [ -n "${GOOGLE_SERVICES_JSON:-}" ]; then
        cp "$GOOGLE_SERVICES_JSON" "$firebase_config"
    fi
    if [ -n "${SIGNING_KEYSTORE:-}" ]; then
        cp "$SIGNING_KEYSTORE" "$upstream_keystore"
        # Gradle reads these as project properties, before the ones in gradle.properties.
        export ORG_GRADLE_PROJECT_RELEASE_KEY_ALIAS=app
        export ORG_GRADLE_PROJECT_RELEASE_KEY_PASSWORD="$SIGNING_PASSWORD"
        export ORG_GRADLE_PROJECT_RELEASE_STORE_PASSWORD="$SIGNING_PASSWORD"
        export ORG_GRADLE_PROJECT_forkPublished=true
        gradle_env+=(-e ORG_GRADLE_PROJECT_RELEASE_KEY_ALIAS -e ORG_GRADLE_PROJECT_RELEASE_KEY_PASSWORD
            -e ORG_GRADLE_PROJECT_RELEASE_STORE_PASSWORD -e ORG_GRADLE_PROJECT_forkPublished)
    fi
    if [ -n "${BUILD_NUMBER:-}" ]; then
        version_code=$(sed -n 's/^APP_VERSION_CODE=\([0-9]*\)$/\1/p' gradle.properties)
        [ -n "$version_code" ] || fail "no APP_VERSION_CODE in gradle.properties (did upstream change it?)"
        # Upstream's build adds one more digit; the app reads the processor type from that one.
        gradle_env+=(-e "ORG_GRADLE_PROJECT_APP_VERSION_CODE=$((version_code * 10000 + 10#$BUILD_NUMBER))")
    fi
fi

docker build -t "$image" - < Dockerfile
mkdir -p "$root/.gradle-cache"
# Mounted at its own path, because telegram-patched/.git points to the repository by absolute path.
docker run --rm -v "$root":"$root" -w "$tree" -e GRADLE_USER_HOME="$root/.gradle-cache" \
    -e OWNER="$(id -u):$(id -g)" -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0='*' \
    "${gradle_env[@]}" "$image" bash -c '
        gradle --no-daemon --parallel --stacktrace \
            :TMessagesProj_App:assembleAfatDebug -Pandroid.injected.build.abi=arm64-v8a \
            -Pandroid.injected.testOnly=false
        rc=$?
        chown -R "$OWNER" . "$GRADLE_USER_HOME"
        exit $rc'

echo "Built: $tree/TMessagesProj_App/build/intermediates/apk/afat/debug/app.apk"
