# Shared CI

Reusable GitHub Actions workflows for Team Sneakymouse. Callers own their triggers,
path filters, prerequisite jobs and concurrency policy. The shared jobs check out
the caller's repository and receive only its two Infisical connection secrets.
Both shared workflows run on the organization's Linux x64 runner `alphaarcadeus`.

## Skipping documentation-only pushes

Both workflows first check whether there is anything to do. On a `push`, they list the
files changed between `github.event.before` and the pushed commit. If every file matches
the `skip-paths` input, nothing is built, published or deployed. Defaults:

```yaml
skip-paths: |
  *.md
  docs/*
  LICENSE*
```

Patterns are bash globs matched against repository-root paths, where `*` also
matches `/` (so `*.md` covers Markdown files in any folder). Pass `skip-paths: ''`
to always run. Other events (`workflow_dispatch`, `pull_request`), a branch's first
push, empty commits, and pushes whose previous commit can't be fetched (for example
after a force-push) always run. Renames count as changes to both paths.

The check writes its decision to the run's summary: on a skip, the list of
documentation files that changed; otherwise, a one-line reason for running.

A skipped run still finishes as `success`. The Mother-Mouse Discord bot reports it as
skipped by finding one of these names, so coordinate with Mother-Mouse-Discord before
renaming either:

- `gradle-publish.yml` checks in the first steps of its only job, so a push waits for one
  runner, not two. On a skip, the step `Skip documentation-only push` runs instead of the
  build.
- `docker-deploy.yml` checks in a separate `changes` job, shown on GitHub as
  `<caller job> / changes`. On a skip, every other job is skipped.

## Gradle publishing

`.github/workflows/gradle-publish.yml` fetches `/Maven` from Infisical, then builds,
checks and publishes to the Sneakyrp repository with Temurin Java 25.
Projects must also configure their Java/Kotlin toolchains and bytecode targets to 25.

Building and publishing are one Gradle run (`gradlew build <publish-task>`), which saves
a second start and configuration. An init script written by the workflow makes every
`PublishToMavenRepository` task depend on every project's `build`, so nothing is uploaded
unless the whole build passed. Projects don't need to declare that themselves. Tests run
with the publishing credentials in their environment; `publish: false` runs, such as
pull request checks, never fetch them.

Each self-hosted runner has its own persistent Gradle home and runs one job at a time, so
jobs reuse its caches and distributions and builds on different runners need no lock.
**Never point two runners at the same Gradle home:** Gradle, paperweight and Fabric Loom
guard its caches with locks that don't work between containers.

Set up a new runner's Gradle home as a copy of an existing runner's, made while that runner
is idle. An empty home fails builds in two ways:

- It has no Gradle distributions, and the runners often cannot reach `services.gradle.org`.
  For the same reason, if a build that needs a new Gradle version cannot download it, copy
  that version's folder under `wrapper/dists/` from a runner that has it.
- It has no [Maven read access](#maven-read-access), so our own artifacts don't resolve.

Before the runner takes jobs, check its Maven read access:

1. `init.d/sneakyrp-maven.init.gradle` exists in the new home, and its `gradle.properties` sets
   `sneakyrpReadUsername` and `sneakyrpReadPassword`.
2. In that runner's container, `https://maven.sneakyrp.com/api/auth/me` answers 200 with those
   credentials (HTTP Basic). A passing build proves nothing: the copied cache and publicly
   readable repositories hide a missing token.

When running a paperweight build by hand in a runner, set `CI=true`, as real jobs do. Without
it, paperweight decompiles Minecraft and the build is killed at the container's memory limit.

```yaml
permissions:
  contents: read
  id-token: write

jobs:
  publish:
    uses: Team-Sneakymouse/ci/.github/workflows/gradle-publish.yml@main
    secrets:
      INFISICAL_IDENTITY_ID: ${{ secrets.INFISICAL_IDENTITY_ID }}
      INFISICAL_DOMAIN: ${{ secrets.INFISICAL_DOMAIN }}
```

Inputs:

- `project-directory`: directory containing the wrapper and build; defaults to `.`.
- `publish-task`: one Gradle task; defaults to `publishMavenPublicationToSneakyrpRepository`.
- `publish`: defaults to `true`; `false` builds/checks without fetching secrets or publishing.
- `runs-on`: JSON runner name or label array; defaults to
  `["self-hosted", "Linux", "X64", "alphaarcadeus"]`.
- `skip-paths`: see [Skipping documentation-only pushes](#skipping-documentation-only-pushes).

Callers: SneakyBagOfHolding, SneakyConfigurableVoice, SneakyDiagnostics,
SneakyDiscordLink, SneakyEconomy, SneakyGroundItems, SneakyInventoryUtils,
SneakyMisc, SneakyPocketbase, SneakySTTEvents and craftengine-resources.
SneakyEconomy keeps publishing disabled. SneakyPocketbase selects its consumer API
publication. CraftEngine uses `integration` and its existing self-hosted runner.
Diagnostics publishes its API, plugin and Ignite companion together with the same
commit-derived version; its separate API release workflow is removed.

### Class access

Paper gives a plugin with a `paper-plugin.yml` another plugin's classes only when it declares that plugin under
`dependencies.server` with `join-classpath: true` (the default when the entry leaves it out). A missing declaration is a
`NoClassDefFoundError` when a player first uses the feature, or goes unnoticed because some other dependency brings the
classes along. So `build` includes the task `classAccess`: it reads every class in the built plugin jar and fails, before
anything is published, when it uses a class of a plugin the descriptor doesn't declare directly. The error names the
classes, the plugin that owns them and the lines to add.

- **Fails:** typed uses, and `Class.forName("...")` with a constant name, which finds the same classes. Annotations and
  generic signatures don't count, because a missing class there does no harm.
- **Only noted:** a lookup through a class loader (`Class.forName(name, init, loader)`, `loadClass`), which works without a
  declaration when it is the other plugin's own loader, and classes whose plugin can't be told (see below).
- **Not seen:** names put together while the plugin runs.
- **Never a violation:** classes the jar bundles, and what the server provides (the JDK, Paper and its libraries), also when
  some plugin bundles them too.
- **Plugins with a `plugin.yml`** see every plugin's classes, so they only get a warning.

**Who owns a class** comes from the compile classpath: the plugin named in the descriptor of the jar that holds it. API jars
have none; [`gradle/ClassAccess.java`](gradle/ClassAccess.java) lists those in `KNOWN`. For a class the classpath doesn't
place, the package tells: `PACKAGES` lists well-known ones, and ours carry the plugin's name (`com.sneakyweather.api`). If a
package of ours doesn't match its plugin's name, add it to `PACKAGES`. When a note says an artifact isn't known to belong to a plugin, add it to `KNOWN`.

The workflow gets the check from this repository at its own commit and adds it with
[`gradle/class-access.init.gradle`](gradle/class-access.init.gradle). To run it on a checkout, with Java 25:

```sh
./gradlew classAccess --init-script <ci checkout>/gradle/class-access.init.gradle
```

The check needs snakeyaml, which comes with paper-api. A project that builds a plugin jar without it on its compile
classpath gets a note instead; today that is only SneakyCharacterManager's root project, whose `:paper` project is checked.

The tests are `java -cp <snakeyaml jar> gradle/ClassAccessTest.java`, run from this repository's root, and
[`gradle/smoke`](gradle/smoke), a small plugin build that has to fail and pass with the init script (see
[`check.yml`](.github/workflows/check.yml)).

## Maven read access

Reading `maven.sneakyrp.com` needs a read token. Builds get it from outside the
repository, so build files carry no read credentials:

- `maven/sneakyrp-maven.init.gradle` is a Gradle init script. Placed in
  `init.d/` of the Gradle user home, it gives every dependency repository on that
  host the Gradle properties `sneakyrpReadUsername` / `sneakyrpReadPassword`.
  Publishing repositories and repositories that declare their own credentials are
  left alone.
- `maven/SneakyrpMavenSetup.java` sets up a developer machine. It embeds a copy of
  the init script: change both together.

Developer machine, once (Java 17 or newer):

```sh
java maven/SneakyrpMavenSetup.java
```

It asks for the token name and secret in a window with a hidden field (in the
terminal when there is no display), checks the token once, then writes the init
script and the two properties into the Gradle user home. A rejected token changes
nothing; do not retry it.

Cloud or CI environment without a prompt: copy the init script into
`$GRADLE_USER_HOME/init.d/` (default `~/.gradle/init.d/`) and provide the token as
`ORG_GRADLE_PROJECT_sneakyrpReadUsername` and
`ORG_GRADLE_PROJECT_sneakyrpReadPassword`.

On the self-hosted runners, the init script and a read token are part of each runner's Gradle
home (see [Gradle publishing](#gradle-publishing)), so callers of `gradle-publish.yml` need
nothing. A workflow on a
GitHub-hosted runner has neither.

## Archiving a Maven artifact

When a plugin repository is archived (merged into another, superseded, renamed to
a new artifact id, or retired), its artifact moves from the `sneakymouse` Maven
repository to the private `archived` repository, same path. The rule and its other
steps are in team-development-policy `policy/retiring-a-plugin.md`. Builds that
still depend on the artifact fail after the move, and so do old commits of the
archived repository.

Developer tokens are read-only, so the move runs here, as the manual workflow
**Archive a Maven artifact** (`.github/workflows/maven-archive.yml`) with the
publishing token from Infisical `/Maven`. That token needs write on `/sneakymouse/`
and `/archived/`.

Inputs:

- `artifact-id`: the id under `io.github.team-sneakymouse`, for example `sneakygrid`.
- `successor`: where it went, for the run summary: `Team-Sneakymouse/<repo> (module: <name>)`,
  the new artifact id, or `none`.
- `no-dependents`: confirms that `gh search code "team-sneakymouse:<artifact-id>:" --owner Team-Sneakymouse`
  found no build that still depends on it. The workflow cannot search private
  repositories itself; a real run refuses without the tick.
- `dry-run`: on by default; lists the versions that would move and changes nothing.

Reposilite has no move, and these jars are backed up nowhere else.
`maven/ArchiveArtifact.java` therefore copies every file (all versions,
`maven-metadata.xml` and checksums) to `archived`, reads each copy back and compares
it byte for byte, and only when every file matches deletes the originals. A mismatch
or error stops before the first delete. Files already in `archived` with the same
bytes count as copied, so a rerun after a failed delete finishes the job; a file
there with different bytes stops it. Run locally with `ARTIFACT_ID`,
`MAVEN_USERNAME` and `MAVEN_PASSWORD` set (`DRY_RUN=false` to move).

Restoring is the same copy in the other direction, done by hand: there is no
workflow for it.

## Docker deployment

`.github/workflows/docker-deploy.yml` fetches `/Registry`, logs in, builds and
pushes an image tagged `latest`. Required credentials are checked before the build.
The workflow does not trigger a rollout: the registry's notification webhook asks
the Watchtower instances to update after every push (see `/docker/registry/config.yml`
on alphaarcadeus).

Images are labeled `org.opencontainers.image.revision` (the caller's commit SHA)
and `org.opencontainers.image.source` (the caller's repository URL), and receive
the build argument `GIT_SHA`. A Dockerfile that wants the commit at runtime adds
`ARG GIT_SHA` and `ENV GIT_SHA=$GIT_SHA`; other Dockerfiles ignore it.

```yaml
permissions:
  contents: read
  id-token: write

jobs:
  deploy:
    uses: Team-Sneakymouse/ci/.github/workflows/docker-deploy.yml@main
    with:
      image-name: my-service
    secrets:
      INFISICAL_IDENTITY_ID: ${{ secrets.INFISICAL_IDENTITY_ID }}
      INFISICAL_DOMAIN: ${{ secrets.INFISICAL_DOMAIN }}
```

Inputs:

- `image-name`: required image name beneath `REGISTRY_HOST`.
- `context`: local build context; defaults to `.`.
- `dockerfile`: optional Dockerfile path; defaults to the context's `Dockerfile`.
- `shared-files`: optional directory below `/opt/hostedtoolcache` (the volume all
  runner containers mount) that an earlier job of the caller's run filled, for build
  inputs Git does not hold (for example plugin jars copied from a server). Its contents
  are copied into the build before it starts; the caller removes the directory. Artifacts
  would be simpler, but the organization's Free-plan artifact quota runs out each month.
- `shared-files-path`: where `shared-files` is copied, relative to the repository root;
  defaults to `context`.
- `skip-paths`: see [Skipping documentation-only pushes](#skipping-documentation-only-pushes).

Callers: craftengine-resources, dclock, Kanboard, media, Mother-Mouse-Discord, OverlayV1, shop,
SneakySTTEvents and SneakySpeedTest. craftengine-resources builds its resource builder
from `builder/`, with plugin jars passed in through `shared-files`, and updates it through
the Watchtower on USArcadeus, triggered by the registry webhook. STT retains its `stt-server/moonshine`
context and path filters. SpeedTest's tests and optional-deployment configuration
check remain in a prerequisite job; deployment is skipped when unconfigured.

## Rollout

1. Publish these workflows to this repository's `main` before merging caller changes.
2. Keep this repository public so both public and private repositories can call it.
   Its visibility was changed to public on 23 October 2026 for this rollout.
3. Confirm caller Actions policies allow `Team-Sneakymouse/ci`, and keep
   `INFISICAL_IDENTITY_ID` and `INFISICAL_DOMAIN` in each caller's secrets.
4. Verify a Maven publish and Docker deployment in GitHub Actions before merging
   the remaining callers. Check Infisical OIDC trust if it restricts workflow refs.

All Infisical fetches use project `lords-of-minecraft`, environment `prod`, and
the caller's identity. No credentials are stored here. Callers currently follow
`@main`; changes merged here apply to their next run. For controlled upgrades,
replace `@main` with a released commit SHA.

Custom deployment pipelines (Lawn, Reposilite, pocketbase and adventure-webui),
legacy credential migrations and reusable composite actions are outside this change.

See [GitHub's reusable workflow documentation](https://docs.github.com/en/actions/how-tos/reuse-automations/reuse-workflows).
