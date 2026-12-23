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
        if (file('android-fixture').isDirectory()) {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}
rootProject.name = 'secure-credentials-consumer'
if (file('android-fixture').isDirectory()) {
    include 'android-fixture'
}
GRADLE
cat > "$consumer/build.gradle" <<GRADLE
import dev.securecredentials.gradle.EmbedCredentials
import dev.securecredentials.gradle.EmbedNativeCredentials
import dev.securecredentials.gradle.RunWithCredentials
import dev.securecredentials.gradle.SecureCredentials
import org.gradle.api.services.ServiceReference

plugins {
    id 'war'
    id 'io.github.juribocca.securecredentials' version '$version'
}

secureCredentials {
    accessor 'dev.securecredentials.fixture.BuildValues'
    jar {
        property 'fixture.jar', 'demo'
        property 'fixture.shared', 'demo'
        property 'fixture-jar', 'demo'
    }
    war {
        property 'fixture.war', 'war_demo'
        property 'fixture.shared', 'war_demo'
    }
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

mkdir -p "$consumer/src/main/java/dev/securecredentials/fixture"
cat > "$consumer/src/main/java/dev/securecredentials/fixture/VerifyArchiveAccessor.java" <<'JAVA'
package dev.securecredentials.fixture;

public final class VerifyArchiveAccessor {
    public static void main(String[] args) {
        boolean war = args[0].equals("war");
        String expected = (war ? "war-" : "") + System.getenv("SCS_FIXTURE_VALUE");
        String specific = war ? BuildValues.fixtureWar() : BuildValues.get("fixture-jar");
        if (!expected.equals(BuildValues.fixtureShared()) || !expected.equals(specific)) {
            throw new AssertionError("The accessor returned a different value.");
        }
        try {
            BuildValues.get(war ? "fixture.jar" : "fixture.war");
            throw new AssertionError("The accessor returned an unconfigured property.");
        } catch (IllegalStateException error) {
            if (!error.getMessage().startsWith("Missing secure credentials property: ")) {
                throw error;
            }
        }
    }
}
JAVA

"$gradle_launcher" "${gradle_args[@]}" help --task scsWhoAmI > "$consumer/tasks.log"
grep -Fq ':scsWhoAmI' "$consumer/tasks.log"
grep -Fxq '     secure credentials' "$consumer/tasks.log"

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

env -u SCS_TOKEN -u SCS_API_URL "$gradle_launcher" "${gradle_args[@]}" --no-build-cache compileJava \
    > "$consumer/compile.log" 2>&1
grep -Fq ':scsGenerateCredentialsAccessor' "$consumer/compile.log"
if grep -Fq ':scsEmbed' "$consumer/compile.log"; then
    echo 'Compiling the accessor unexpectedly scheduled credential embedding.' >&2
    exit 1
fi

"$gradle_launcher" "${gradle_args[@]}" --no-configuration-cache --no-build-cache \
    scsWhoAmI verifyValue verifyProcess embedFixture embedNativeFixture jar war > "$consumer/success.log" 2>&1
grep -Fq 'Allowed secret names: demo' "$consumer/success.log"
grep -Fq 'WARNING [:scsEmbedJarCredentials]' "$consumer/success.log"
grep -Fq 'WARNING [:scsEmbedWarCredentials]' "$consumer/success.log"
python3 - "$consumer" <<'PYTHON'
import os
from pathlib import Path
import subprocess
import sys
from zipfile import ZipFile

consumer = Path(sys.argv[1])
build = consumer / "build"
expected = os.environ["SCS_FIXTURE_VALUE"]
assert "fixture=" + expected in (build / "fixture/secure-credentials.properties").read_text().splitlines()
escaped = "".join(f"\\x{byte:02x}" for byte in expected.encode())
assert f'#define FIXTURE_VALUE "{escaped}"' in (build / "native-fixture/scs_credentials.h").read_text().splitlines()
for suffix, directory in (("jar", ""), ("war", "WEB-INF/classes/")):
    artifact, = (build / "libs").glob(f"*.{suffix}")
    with ZipFile(artifact) as archive:
        properties = archive.read(directory + "secure-credentials.properties").decode().splitlines()
        packaged_value = expected if suffix == "jar" else "war-" + expected
        entries = {f"fixture.{suffix}={packaged_value}", f"fixture.shared={packaged_value}"}
        if suffix == "jar":
            entries.add(f"fixture-jar={packaged_value}")
        assert {line for line in properties if not line.startswith("#")} == entries
        accessor = archive.read(directory + "dev/securecredentials/fixture/BuildValues.class")
        assert expected.encode() not in accessor
        classpath = artifact
        if suffix == "war":
            unpacked = consumer / "exploded-war"
            archive.extractall(unpacked)
            classpath = unpacked / directory
    env = {key: value for key, value in os.environ.items() if key not in ("SCS_TOKEN", "SCS_API_URL")}
    subprocess.run(["java", "-cp", str(classpath), "dev.securecredentials.fixture.VerifyArchiveAccessor", suffix],
                   env=env, check=True)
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

if [[ ${1:-} == --coverage ]]; then
    mkdir -p "$consumer/android-fixture/src/main/cpp"
    cat > "$consumer/android-fixture/build.gradle" <<'GRADLE'
plugins {
    id 'com.android.application' version '8.13.0'
    id 'io.github.juribocca.securecredentials'
}

repositories {
    google()
    mavenCentral()
}

android {
    namespace 'dev.securecredentials.fixture'
    compileSdk 36
    defaultConfig {
        minSdk 23
        ndk.abiFilters 'arm64-v8a'
    }
    flavorDimensions 'environment'
    productFlavors {
        demo { dimension 'environment' }
        prod { dimension 'environment' }
    }
    ndkVersion '27.0.12077973'
    externalNativeBuild.cmake {
        path file('src/main/cpp/CMakeLists.txt')
        version '3.22.1'
    }
}

secureCredentials {
    android {
        accessor 'dev.securecredentials.fixture.AndroidBuildValues'
        flavor('environment', 'demo') {
            resValue 'string', 'fixture_value', 'demo'
        }
        buildType('debug') {
            buildConfigField 'FIXTURE_VALUE', 'demo'
        }
        variant('demoDebug') {
            asset 'fixture', 'demo'
            nativeHeader 'FIXTURE_VALUE', 'demo'
        }
        allVariants {
            resValue 'string', 'shared_value', 'demo'
        }
    }
}
GRADLE
    mkdir -p "$consumer/android-fixture/src/main/java/dev/securecredentials/fixture"
    cat > "$consumer/android-fixture/src/main/java/dev/securecredentials/fixture/AssetConsumer.java" <<'JAVA'
package dev.securecredentials.fixture;

import android.content.Context;

final class AssetConsumer {
    String readAsset(Context context) {
        return AndroidBuildValues.fixture(context);
    }
}
JAVA
    cat > "$consumer/android-fixture/src/main/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" />
XML
    cat > "$consumer/android-fixture/src/main/cpp/CMakeLists.txt" <<'CMAKE'
cmake_minimum_required(VERSION 3.22.1)
project(scs_fixture C)
add_library(scs_fixture SHARED fixture.c)
target_include_directories(scs_fixture PRIVATE "${SCS_GENERATED_INCLUDE_DIR}")
CMAKE
    cat > "$consumer/android-fixture/src/main/cpp/fixture.c" <<'C'
#include "scs_credentials.h"
const char *scs_fixture(void) {
    return FIXTURE_VALUE;
}
C
    if ! "$gradle_launcher" "${gradle_args[@]}" --no-build-cache \
        :android-fixture:assembleDemoDebug :android-fixture:compileProdReleaseJavaWithJavac \
        > "$consumer/android.log" 2>&1; then
        grep -Fv -f <(printf '%s\n' "$SCS_TOKEN" "$SCS_FIXTURE_VALUE") "$consumer/android.log" >&2
        exit 1
    fi
    python3 - "$consumer/android-fixture/build" <<'PYTHON'
import os
from pathlib import Path
import sys
from zipfile import ZipFile

build = Path(sys.argv[1])
expected = os.environ["SCS_FIXTURE_VALUE"]
apk, = (build / "outputs/apk/demo/debug").glob("*.apk")
with ZipFile(apk) as archive:
    assert f"fixture={expected}" in archive.read("assets/secure-credentials.properties").decode().splitlines()
    assert expected.encode() in archive.read("lib/arm64-v8a/libscs_fixture.so")
    assert any(b"Ldev/securecredentials/fixture/AndroidBuildValues;" in archive.read(name)
               for name in archive.namelist() if name.startswith("classes") and name.endswith(".dex"))

accessor = Path("dev/securecredentials/fixture/AndroidBuildValues.java")
generated_sources = build / "generated/sources/secure-credentials"
debug_accessor = (generated_sources / "demoDebug" / accessor).read_text()
release_accessor = (generated_sources / "prodRelease" / accessor).read_text()
assert debug_accessor == release_accessor
assert expected not in debug_accessor

build_config, = (build / "generated/source/buildConfig/demo/debug").rglob("BuildConfig.java")
assert f'FIXTURE_VALUE = "{expected}"' in build_config.read_text()
generated, = (build / "generated/res/resValues/prod/release").rglob("*.xml")
assert 'name="shared_value"' in generated.read_text()
assert 'name="fixture_value"' not in generated.read_text()
PYTHON
    grep -Fq 'WARNING [:android-fixture:scsEmbedDemoDebugAssets]' "$consumer/android.log"
    grep -Fq 'WARNING [:android-fixture:scsEmbedDemoDebugNativeHeader]' "$consumer/android.log"
    if grep -Fq ':android-fixture:scsEmbedProdReleaseAssets' "$consumer/android.log"; then
        echo 'The unconfigured Android variant unexpectedly generated a credentials asset.' >&2
        exit 1
    fi
fi

if grep -Fq -f <(printf '%s\n' "$SCS_TOKEN" "$SCS_FIXTURE_VALUE") \
    "$consumer"/*.log; then
    echo 'The plugin wrote a fixture token or value to its build log.' >&2
    exit 1
fi
if [[ ${1:-} == --coverage ]]; then
    test -s "$coverage"
fi
echo 'Verified staged plugin resolution, HTTPS reads and errors, process delivery, and embedded resources.'
