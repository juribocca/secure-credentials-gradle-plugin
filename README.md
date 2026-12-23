# Secure Credentials Gradle Plugin

Secure Credentials retrieves named confidential values from a compatible HTTPS API during Gradle task execution. Use JDK 17 or later. The release checks use Gradle 8.14.5 and Android Gradle Plugin 8.13.0.

## Apply the plugin

```groovy
plugins {
    id 'io.github.juribocca.securecredentials' version '0.0.2'
}
```

```kotlin
plugins {
    id("io.github.juribocca.securecredentials") version "0.0.2"
}
```

Set `SCS_API_URL` to the HTTPS origin of a compatible backend. Use a scoped token from your backend administrator. Set `SCS_TOKEN` in the build environment, or set `secureCredentials.token` in the `gradle.properties` file under Gradle User Home (`~/.gradle` by default). The environment variable takes precedence. If your server uses a private CA, set `SCS_CA_CERT` to the path of its PEM certificate. Run `./gradlew scsWhoAmI` from the consuming project to check the configured identity and scope without printing the token. Use `gradlew.bat` on Windows.

Run `./gradlew tasks --group "secure credentials"` to find `scsWhoAmI` and the embedding or process tasks configured in the project.

## Choose a destination

| Destination | Gradle configuration | How to read the value |
| --- | --- | --- |
| Child process | `RunWithCredentials` | Environment, standard input, or a temporary file |
| JAR or WAR | `jar { property ... }` or `war { property ... }` | Classpath properties file or generated accessor |
| Android build config | `buildConfigField` | `BuildConfig.FIELD_NAME` |
| Android string resource | `resValue` | `context.getString(R.string.resource_name)` |
| Android asset | `asset` | Android asset manager or generated accessor with an app `Context` |
| Android CMake target | `nativeHeader` | Macro from `scs_credentials.h` |

For JAR, WAR and Android embedding, build with `--no-build-cache --no-configuration-cache`. The generator stops before retrieving values if either cache is active. Anyone with access to the archive or native library can extract embedded values.

## Pass a value to a build process

Use the `SecureCredentials` build service inside task actions, or configure a `RunWithCredentials` task. This example exposes the API value named `deployment_token` to a local tool as `DEPLOYMENT_TOKEN`.

```kotlin
import dev.securecredentials.gradle.RunWithCredentials

tasks.register<RunWithCredentials>("runDeploymentTool") {
    executable.set(layout.projectDirectory.file("tools/deploy").asFile.absolutePath)
    environmentSecrets.put("DEPLOYMENT_TOKEN", "deployment_token")
}
```

Run `./gradlew runDeploymentTool`. Use `stdinSecret.set("secret_name")` for standard input or `fileSecrets.put("CREDENTIAL_FILE", "secret_name")` to pass a temporary file path through the named environment variable.

## JAR and WAR credentials DSL

Declare each archive explicitly in the module's top-level `secureCredentials` block. Apply the Gradle `java` plugin for `jar` and the `war` plugin for `war`. The `war` plugin also applies `java`.

```groovy
secureCredentials {
    accessor 'com.example.build.SecureBuildValues'
    jar {
        property 'service.endpoint', 'cli_endpoint'
    }
    war {
        property 'service.endpoint', 'web_endpoint'
    }
}
```

In `build.gradle.kts`, use the same blocks with function calls.

```kotlin
secureCredentials {
    accessor("com.example.build.SecureBuildValues")
    jar {
        property("service.endpoint", "cli_endpoint")
    }
    war {
        property("service.endpoint", "web_endpoint")
    }
}
```

Each `property` maps an archive property name to a secret name in the API. The standard `jar` task places `secure-credentials.properties` at the root of the JAR. The standard `war` task places its own file at `WEB-INF/classes/secure-credentials.properties`.

`accessor` optionally generates a Java class in the module's main source set. Import it anywhere in the module's application code. Compilation generates the class from property names without contacting the API. The class reads the packaged properties file at runtime.

```java
import com.example.build.SecureBuildValues;

String endpoint = SecureBuildValues.serviceEndpoint();
```

The accessor generates methods such as `serviceEndpoint()` for keys like `service.endpoint`. Use `SecureBuildValues.get("service.endpoint")` for any key, including keys with names that cannot be mapped to a unique Java method. Each artifact supplies its own values. The accessor reports a missing resource or property with `IllegalStateException`. When running from unpackaged classes, provide a classpath properties file with fictional values for tests.

Run `./gradlew jar war --no-build-cache --no-configuration-cache` for a project that uses both blocks. The tasks warn that values can be extracted from the archives. For custom archive tasks, wire the output of an `EmbedCredentials` task directly.

## Android credentials DSL

Apply the plugin alongside `com.android.application` or `com.android.library` in each module that uses it. Declare `secureCredentials` at the top level of the build file. The following Kotlin DSL example assumes the Android module already declares an `environment` flavor dimension with `demo` and `prod` flavors, and configures an external CMake build.

```kotlin
secureCredentials {
    android {
        accessor("com.example.build.SecureBuildValues")
        buildType("debug") {
            buildConfigField("PARTNER_ID", "partner_id")
            asset("partner.endpoint", "partner_endpoint")
            nativeHeader("PARTNER_NATIVE_VALUE", "partner_native_value")
        }
        flavor("environment", "demo") {
            resValue("string", "partner_label", "demo_partner_label")
        }
        flavor("environment", "prod") {
            resValue("string", "partner_label", "prod_partner_label")
        }
    }
}
```

Use `variant('demoDebug')` for a single full variant name, `buildType('debug')` for every debug variant, `flavor('environment', 'demo')` for a flavor across build types, or `allVariants { ... }` to include every variant. Matching declarations combine. If two matching declarations map the same destination to different secret names, the build fails.

`accessor` optionally generates a Java class for Android asset properties. Call `SecureBuildValues.get(context, "partner.endpoint")` or `SecureBuildValues.partnerEndpoint(context)` from Java or Kotlin, passing a `Context` from the app. The class reads `assets/secure-credentials.properties` at runtime through that context's `AssetManager`. Every variant can compile against the same class. A call throws `IllegalStateException` if the current variant has no credentials asset or lacks the requested property. [Android AssetManager reference](https://developer.android.com/reference/android/content/res/AssetManager)

`buildConfigField` creates a Java `String` field. `resValue` creates a string resource. Entries declared with `asset` share `assets/secure-credentials.properties`. `nativeHeader` creates C/C++ string macros in `scs_credentials.h` for the selected variant and requires an Android external CMake build. To use the header in a target, add the include directory to its `CMakeLists.txt` and include the header where the macro is needed.

```cmake
if(DEFINED SCS_GENERATED_INCLUDE_DIR)
    target_include_directories(my_native_target PRIVATE "${SCS_GENERATED_INCLUDE_DIR}")
    target_compile_definitions(my_native_target PRIVATE SCS_HAS_CREDENTIALS)
endif()
```

```cpp
#ifdef SCS_HAS_CREDENTIALS
#include "scs_credentials.h"
#endif

const char* partnerValue() {
#ifdef SCS_HAS_CREDENTIALS
    return PARTNER_NATIVE_VALUE;
#else
    return nullptr;
#endif
}
```

Build the intended variant with `./gradlew :app:assembleDemoDebug --no-build-cache --no-configuration-cache`. The plugin logs a warning and generated files remain under the module's build directory. APKs, AARs and native libraries can expose any values they contain.

## Build from source

Run `./gradlew build` from this repository with JDK 17 or later. On Windows, run `gradlew.bat build`.

To verify the staged plugin and reproduce the CI coverage gate, use Bash, Python 3 and OpenSSL. Set `ANDROID_HOME` to an Android SDK with Platform 36, Build Tools 35.0.0, NDK 27.0.12077973 and CMake 3.22.1 installed.

```sh
./gradlew build publishAllPublicationsToReleaseStagingRepository prepareCoverageAgent
bash scripts/verify-staged-plugin.sh --coverage
./gradlew integrationCoverageVerification
```

The tests exercise HTTPS reads and errors, identity lookup, delivery to child processes, resource embedding and an Android variant built from the DSL. The gate requires at least 80% line coverage and 49% branch coverage. Find the HTML and XML report under `build/reports/jacoco/integrationCoverageReport/`.

The plugin is licensed under [Apache-2.0](LICENSE). See [Gitflow and release pipeline](GITFLOW.md) for branch rules and publication.
