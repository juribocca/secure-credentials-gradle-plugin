#!/usr/bin/env bash
set -euo pipefail
umask 077

plugin_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
gradle_launcher=${GRADLE_LAUNCHER:-$plugin_dir/gradlew}
version=$(awk -F"'" '$1 == "version = " {print $2}' "$plugin_dir/build.gradle")
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
consumer=$(mktemp -d)
trap 'rm -rf "$consumer"' EXIT

export SCS_STAGING_REPOSITORY="$plugin_dir/build/release-repository"
cat > "$consumer/settings.gradle" <<'GRADLE'
pluginManagement {
    repositories {
        maven { url = uri(System.getenv('SCS_STAGING_REPOSITORY')) }
    }
}
rootProject.name = 'secure-credentials-consumer'
GRADLE
cat > "$consumer/build.gradle" <<GRADLE
plugins {
    id 'io.github.juribocca.securecredentials' version '$version'
}
GRADLE

"$gradle_launcher" -p "$consumer" help --task scsWhoAmI > "$consumer/tasks.log"
grep -Fq ':scsWhoAmI' "$consumer/tasks.log"

fixture_token=$(openssl rand -base64 64 | tr '/+' '_-' | tr -d '=\n')
if env -u SCS_API_URL SCS_TOKEN="scs_$fixture_token" \
    "$gradle_launcher" -p "$consumer" scsWhoAmI > "$consumer/identity.log" 2>&1; then
    echo 'The identity task accepted the placeholder API URL.' >&2
    exit 1
fi
grep -Fq 'The default API URL is a placeholder. Set SCS_API_URL.' "$consumer/identity.log"
if grep -Fq -f <(printf 'scs_%s\n' "$fixture_token") "$consumer/identity.log"; then
    echo 'The identity task wrote the test token to its build log.' >&2
    exit 1
fi
echo 'Verified Maven plugin resolution, identity task registration and the placeholder URL guard.'
