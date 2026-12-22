# Secure Credentials Gradle Plugin

Secure Credentials retrieves named confidential values from a compatible HTTPS API during Gradle task execution. The plugin targets Java 17. The repository contains the Gradle plugin sources.

## Apply the plugin

```groovy
plugins {
    id 'io.github.juribocca.securecredentials' version '0.0.1'
}
```

Set `SCS_API_URL` to the HTTPS origin of a compatible backend and provide a scoped token through `SCS_TOKEN` or the `secureCredentials.token` property in Gradle User Home. Run `./gradlew scsWhoAmI` from the consuming project to check the configured identity and scope without printing the token.

Use the `SecureCredentials` build service inside task actions. The `RunWithCredentials` task can pass values to child processes through their environment, standard input, or temporary files. The embedding tasks require `--no-build-cache --no-configuration-cache`. Anyone with access to an artifact can extract values embedded in it.

## Build from source

Run `./gradlew build` from this repository with JDK 17 or later. On Windows, run `gradlew.bat build`.

To verify the staged plugin from a disposable consumer project and reproduce the CI coverage gate, use Bash, Python 3 and OpenSSL.

```sh
./gradlew build publishAllPublicationsToReleaseStagingRepository prepareCoverageAgent
bash scripts/verify-staged-plugin.sh --coverage
./gradlew integrationCoverageVerification
```

The tests exercise HTTPS reads and errors, identity lookup, delivery to child processes and resource embedding. The gate requires at least 80% line coverage and 49% branch coverage. Find the HTML and XML report under `build/reports/jacoco/integrationCoverageReport/`.

Use this private repository for development. The [public source snapshot](https://github.com/juribocca/secure-credentials-gradle-plugin) is archived. The plugin is licensed under [Apache-2.0](LICENSE). See [Gitflow and release pipeline](GITFLOW.md) for branch rules and publication.
