# Gitflow and release pipeline

Use a separate branch and pull request for each change. Keep commit subjects short and imperative. Describe the change, link the issue when available, and list the checks you ran.

| Branch | Start from | Merge into |
| --- | --- | --- |
| `feature/<name>` | `develop` | `develop` |
| `bugfix/<name>` | `develop` | `develop` |
| `release/<version>` | `develop` | `main`, then merge `main` back into `develop` |
| `hotfix/<name>` | `main` | `main`, then merge `main` back into `develop` and any active release branch |

`main` is the release branch. `develop` integrates work for the next release. Review pull requests and wait for the relevant CI job to pass before merging. When the repository plan supports rulesets, require a pull request and the CI status check on `main` and `develop`, and restrict updates to release tags. The workflows check release ancestry even where branch protection is unavailable.

## Release a version

1. In the release or hotfix branch, set the Gradle project version to `MAJOR.MINOR.PATCH` and update any consumer or release documentation affected by the change. The service version is independent of its API contract version.
2. Merge the release into `main` after the CI checks pass. Create a `vMAJOR.MINOR.PATCH` tag on the release commit in `main` and push the tag. Leave published tags fixed.
3. Check the publication job and verify the package at its versioned location. Merge `main` back into `develop` so subsequent work includes the release fixes and version changes.

## Backend

The service workflow runs the Gradle build, SpotBugs, Redocly's OpenAPI lint and the isolated HTTPS/MariaDB integration suite. The SpotBugs baseline records existing findings by class, method and bug pattern. Remove each entry when the finding is addressed.

A matching version tag on `main` publishes a multi-architecture AMD64 and ARM64 image to `ghcr.io/<owner>/secure-credentials-service:<version>` using the workflow's `GITHUB_TOKEN`. The publication uses the tagged backend sources. Deploy the versioned image to Oracle separately when a VM is available.

## Gradle plugin

The archived public plugin repository is the `0.0.1` source snapshot. The workspace contains a separate workflow for a standalone copy of `gradle-plugin/` with the Gradle wrapper at its root. Before hosting an active plugin pipeline, choose an editable repository and update the plugin's `website` and `vcsUrl` if the canonical source moves.

The plugin workflow runs Gradle validation, SpotBugs and a consumer build against the staged Maven plugin. A matching version tag on `main` validates the publication metadata and submits the plugin to the Gradle Plugin Portal. Configure `GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET` as secrets in the `gradle-plugin-portal` environment of the active repository. Pull-request verification uses neither secret. The portal's release review is separate from the workflow result.
