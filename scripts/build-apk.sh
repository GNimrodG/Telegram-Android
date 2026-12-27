#!/bin/bash
# Builds the debug app (arm64) from telegram-patched/ in upstream's own Docker toolchain.
#
#   scripts/build-apk.sh [<env file>]        default: telegram-api.env in the repository root
#
# The env file holds your own credentials (git-ignored; keep it private):
#   TELEGRAM_API_ID=1234567                  from https://my.telegram.org/auth?to=apps; the published
#   TELEGRAM_API_HASH=<32 hex characters>    api_id is refused at login (API_ID_PUBLISHED_FLOOD)
#   TELEGRAM_MAPS_KEY=AIza...                optional: a Google Maps key for org.telegram.messenger.beta
#                                            and this build's signing certificate; without it only
#                                            the OpenStreetMap map works
# They are written into upstream's files for the build only and taken out again afterwards.
#
# Install the result with `adb install -t <apk>` (a debug build is test-only).
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
env_file=$(realpath -m "${1:-$root/telegram-api.env}")
tree="$root/telegram-patched"
image=telegram-android-build
buildvars=TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java
manifests=(TMessagesProj/config/debug/AndroidManifest.xml TMessagesProj/config/debug/AndroidManifest_SDK23.xml)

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
[ -z "$(git status --porcelain -- "$buildvars" "${manifests[@]}")" ] ||
    fail "$buildvars or a debug manifest has uncommitted changes"

[ -r "$env_file" ] || fail "no $env_file (see the top of this script)"
# shellcheck source=/dev/null
. "$env_file"
[[ "${TELEGRAM_API_ID:-}" =~ ^[0-9]+$ ]] || fail "TELEGRAM_API_ID must be digits"
[[ "${TELEGRAM_API_HASH:-}" =~ ^[0-9a-f]{32}$ ]] || fail "TELEGRAM_API_HASH must be 32 lowercase hex characters"
[[ "${TELEGRAM_MAPS_KEY:-}" =~ ^(AIza[0-9A-Za-z_-]{35})?$ ]] || fail "TELEGRAM_MAPS_KEY does not look like a Google API key"

trap 'git checkout --quiet -- "$buildvars" "${manifests[@]}"' EXIT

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

docker build -t "$image" - < Dockerfile
mkdir -p "$root/.gradle-cache"
# Mounted at its own path, because telegram-patched/.git points to the repository by absolute path.
docker run --rm -v "$root":"$root" -w "$tree" -e GRADLE_USER_HOME="$root/.gradle-cache" \
    -e OWNER="$(id -u):$(id -g)" -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0='*' \
    "$image" bash -c '
        gradle --no-daemon --parallel --stacktrace \
            :TMessagesProj_App:assembleAfatDebug -Pandroid.injected.build.abi=arm64-v8a
        rc=$?
        chown -R "$OWNER" . "$GRADLE_USER_HOME"
        exit $rc'

echo "Built: $tree/TMessagesProj_App/build/intermediates/apk/afat/debug/app.apk"
