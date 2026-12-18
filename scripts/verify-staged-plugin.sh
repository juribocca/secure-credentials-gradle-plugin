#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077

plugin_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
gradle_launcher=${GRADLE_LAUNCHER:-$plugin_dir/gradlew}
version=$(awk -F"'" '$1 == "version = " {print $2}' "$plugin_dir/build.gradle")
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
consumer=$(mktemp -d)
fixture_pid=
trap 'if [[ -n $fixture_pid ]]; then kill "$fixture_pid" 2>/dev/null || true; wait "$fixture_pid" 2>/dev/null || true; fi; rm -rf "$consumer"' EXIT

gradle_args=(-p "$consumer")
case "${1:-}" in
    '') ;;
    --coverage)
        agent="$plugin_dir/build/jacoco/agent/jacocoagent.jar"
        coverage="$plugin_dir/build/jacoco/integration/plugin.exec"
        class_dump="$plugin_dir/build/jacoco/class-dump"
        test -s "$agent"
        mkdir -p "$(dirname "$coverage")"
        rm -f "$coverage"
        rm -rf -- "$class_dump"
        gradle_args+=(--no-daemon --no-configuration-cache -Dorg.gradle.internal.instrumentation.agent=false
            "-Dorg.gradle.jvmargs=-Xmx512m '-javaagent:$agent=destfile=$coverage,classdumpdir=$class_dump,includes=dev.securecredentials.gradle.*'")
        ;;
    *) echo 'Usage: verify-staged-plugin.sh [--coverage]' >&2; exit 2 ;;
esac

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
import dev.securecredentials.gradle.EmbedCredentials
import dev.securecredentials.gradle.EmbedNativeCredentials
import dev.securecredentials.gradle.RunWithCredentials
import dev.securecredentials.gradle.SecureCredentials
import org.gradle.api.services.ServiceReference

plugins {
    id 'io.github.juribocca.securecredentials' version '$version'
}

abstract class VerifyValue extends DefaultTask {
    @ServiceReference('secureCredentials')
    abstract Property<SecureCredentials> getCredentials()

    @Input
    abstract Property<String> getValueName()

    @TaskAction
    void verify() {
        byte[] actual = credentials.get().read(valueName.get())
        try {
            if (!Arrays.equals(actual, System.getenv('SCS_FIXTURE_VALUE').getBytes('UTF-8'))) {
                throw new GradleException('The HTTPS fixture returned the wrong value.')
            }
        } finally {
            Arrays.fill(actual, (byte) 0)
        }
    }
}

['verifyValue': 'demo', 'verifyDenied': 'denied', 'verifyBadType': 'bad_type'].each { taskName, fixtureName ->
    tasks.register(taskName, VerifyValue) { valueName.set(fixtureName) }
}
tasks.register('verifyProcess', RunWithCredentials) {
    executable.set('python3')
    arguments.set([file('verify-process.py').absolutePath])
    environmentSecrets.put('FIXTURE_ENV', 'demo')
    fileSecrets.put('FIXTURE_FILE', 'demo')
    stdinSecret.set('demo')
}
tasks.register('embedFixture', EmbedCredentials) {
    entries.put('fixture', 'demo')
    outputDirectory.set(layout.buildDirectory.dir('fixture'))
}
tasks.register('embedNativeFixture', EmbedNativeCredentials) {
    entries.put('FIXTURE_VALUE', 'demo')
    outputDirectory.set(layout.buildDirectory.dir('native-fixture'))
}
GRADLE

"$gradle_launcher" "${gradle_args[@]}" help --task scsWhoAmI > "$consumer/tasks.log"
grep -Fq ':scsWhoAmI' "$consumer/tasks.log"

SCS_TOKEN="scs_$(openssl rand -base64 64 | tr '/+' '_-' | tr -d '=\n')"
export SCS_TOKEN
export SCS_FIXTURE_VALUE
SCS_FIXTURE_VALUE=$(openssl rand -hex 16)
if env -u SCS_API_URL "$gradle_launcher" "${gradle_args[@]}" scsWhoAmI > "$consumer/identity.log" 2>&1; then
    echo 'The identity task accepted the placeholder API URL.' >&2
    exit 1
fi
grep -Fq 'The default API URL is a placeholder. Set SCS_API_URL.' "$consumer/identity.log"

cat > "$consumer/certificate.cnf" <<'OPENSSL'
[req]
distinguished_name = dn
x509_extensions = fixture
[dn]
[fixture]
subjectAltName = IP:127.0.0.1
OPENSSL
openssl req -new -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=localhost \
    -config "$consumer/certificate.cnf" -keyout "$consumer/key.pem" -out "$consumer/certificate.pem" \
    > "$consumer/tls.log" 2>&1
SCS_FIXTURE_TOKEN="$SCS_TOKEN" python3 "$plugin_dir/scripts/https-fixture.py" \
    "$consumer/certificate.pem" "$consumer/key.pem" > "$consumer/port" 2> "$consumer/server.log" &
fixture_pid=$!
for ((attempt = 0; attempt < 50; attempt++)); do
    [[ -s "$consumer/port" ]] && break
    sleep 0.1
done
port=$(< "$consumer/port")
[[ $port =~ ^[0-9]+$ ]]
export SCS_API_URL="https://127.0.0.1:$port" SCS_CA_CERT="$consumer/certificate.pem"

cat > "$consumer/verify-process.py" <<'PYTHON'
import os
from pathlib import Path
import sys

expected = os.environ["SCS_FIXTURE_VALUE"].encode()
assert os.environ["FIXTURE_ENV"].encode() == expected
assert Path(os.environ["FIXTURE_FILE"]).read_bytes() == expected
assert sys.stdin.buffer.read() == expected
assert "SCS_TOKEN" not in os.environ
PYTHON

"$gradle_launcher" "${gradle_args[@]}" --no-configuration-cache --no-build-cache \
    scsWhoAmI verifyValue verifyProcess embedFixture embedNativeFixture > "$consumer/success.log" 2>&1
grep -Fq 'Allowed secret names: demo' "$consumer/success.log"
python3 - "$consumer" <<'PYTHON'
import os
from pathlib import Path
import sys

build = Path(sys.argv[1]) / "build"
expected = os.environ["SCS_FIXTURE_VALUE"]
assert "fixture=" + expected in (build / "fixture/secure-credentials.properties").read_text().splitlines()
escaped = "".join(f"\\x{byte:02x}" for byte in expected.encode())
assert f'#define FIXTURE_VALUE "{escaped}"' in (build / "native-fixture/scs_credentials.h").read_text().splitlines()
PYTHON

expect_failure() {
    local task=$1 message=$2
    if "$gradle_launcher" "${gradle_args[@]}" "$task" > "$consumer/$task.log" 2>&1; then
        echo "The $task fixture unexpectedly succeeded." >&2
        exit 1
    fi
    grep -Fq "$message" "$consumer/$task.log"
}
expect_failure verifyDenied 'The secrets API returned HTTP 403.'
expect_failure verifyBadType 'The secrets API returned an unexpected content type.'

if grep -Fq -f <(printf '%s\n' "$SCS_TOKEN" "$SCS_FIXTURE_VALUE") \
    "$consumer/identity.log" "$consumer/success.log" "$consumer/verifyDenied.log" "$consumer/verifyBadType.log"; then
    echo 'The plugin wrote a fixture token or value to its build log.' >&2
    exit 1
fi
if [[ ${1:-} == --coverage ]]; then
    test -s "$coverage"
fi
echo 'Verified staged plugin resolution, HTTPS reads and errors, process delivery, and embedded resources.'
