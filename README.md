## Jeno — a modern cargo for Java

[![Latest release](https://img.shields.io/github/v/release/dzb/jeno-cargo?label=release)](https://github.com/dzb/jeno-cargo/releases/latest) [![JDK](https://img.shields.io/badge/JDK-25%2B-orange)](https://jdk.java.net/25/) ![runtime deps](https://img.shields.io/badge/runtime%20deps-0-brightgreen)

A package manager and build tool for Java, built to replace Maven for the
Freeway ecosystem — and then to outgrow that role.

Jeno is **self-hosting**: once a javac bootstrap compiles the current tree,
Jeno locks, builds, tests, packages and publishes that same tree. Every release
you download exercised the build tool from the code being released, not a
previous binary that could hide a build-system change.

**Linux/macOS**

```bash
curl -fsSL https://github.com/dzb/jeno-cargo/releases/latest/download/install.sh | bash
jeno --version
```

**Windows** (PowerShell; Windows 10 1803+ provides `tar.exe`)

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -Command "irm https://github.com/dzb/jeno-cargo/releases/latest/download/install.ps1 | iex"
jeno --version
```

Both installers need JDK 25+. Windows appends `%USERPROFILE%\.jeno\bin` to the
user PATH; `jeno upgrade` verifies the release's tar and `install.ps1` minisign signatures plus
sha256 before installing. If you are still on 0.3.9 or earlier, the *old* binary performs the
first upgrade and only checks sha256 — verify the release manually or run the published
installer once (see RELEASE.md).

**Docs** · [DESIGN.md](DESIGN.md) (ADR summary D1–D33, every decision traceable) · [SPEC.md](SPEC.md) (the contract: files, CLI, artifacts) · [RELEASE.md](RELEASE.md) (release runbook) · [REMINDS.md](REMINDS.md) (deliberate tradeoffs) · [docs/history-0.2.md](docs/history-0.2.md) (why the 0.2 line looks the way it does) · [docs/compat-matrix.md](docs/compat-matrix.md) (real POMs against Central) · [docs/pom-migration.md](docs/pom-migration.md) (init --pom on real projects; [java] + local/Central parents + BOM imports) · [docs/release-e2e.md](docs/release-e2e.md) (a real gh release + clean-HOME install) · [LESSONS.md](LESSONS.md) (what each incident taught)

---

## Why not Maven

Maven solved dependency management for a generation, and its model has three
costs Jeno refuses to inherit:

| Maven | Jeno |
|---|---|
| XML descriptors, mutable and inheritance-heavy | TOML, closed schema, no property interpolation |
| Central is *the* registry | any URL that serves bytes is a registry |
| plugins and profiles, unbounded configuration | zero plugins; `[scripts]` and build flags |
| version ranges and silent conflict resolution | exact versions; conflicts are errors with paths |
| transitive dependencies quietly on the compile path | **strict visibility**: declared deps compile, plus only explicitly exported `[deps-api]` edges |

The last one is the core.**Jeno compiles against exactly what you declared.**
Anything transitive is runtime-only. If you import a class you did not
declare, the build fails — by construction, not by convention. That one rule
eliminates the entire class of `NoSuchMethodError` archaeology.

## The three ideas

### 1. Semantic-aware MVS, not version ranges

Every dependency is pinned to an exact version. When two paths demand the same
artifact, Jeno resolves per id:

- **same major** → take the max (Maven's ordering)
- **different majors** → **hard conflict**, with both introduction paths named
- non-semver versions (calendar versions, `30.0-jre`) → plain max-wins

The reasoning: silently taking the max across a major version boundary is
exactly how a program compiles cleanly and dies at runtime. Jeno refuses to be
an accomplice. The exits are named: align the versions, or pin one in
`[overrides]`. A declared dependency may also be pinned in `[overrides]` when
the two version strings are byte-identical; the override then unifies every transitive path
on that version.

`[replacements]` substitutes a different coordinate — group/artifactId, not
just the version — everywhere the old id is required:

```toml
[replacements]
"dom4j:dom4j" = "org.dom4j:dom4j:2.2.0"
"org.bouncycastle:bcprov-jdk15on" = "org.bouncycastle:bcprov-jdk18on:1.87"
```

The old coordinate never enters the graph or lock; the new coordinate's own
dependencies are resolved in its place. `[exclusions]` removes transitive
artifacts from a declared dependency's subtree, Maven-style:

```toml
[exclusions]
"com.alipay.sdk:alipay-sdk-java" = ["dom4j:dom4j", "org.bouncycastle:bcprov-jdk15on"]
```

Patterns are `group:artifact` and may use `*` on either side. Both are
consumer-side resolver rules; `jeno tree` and `jeno why` mark replacement
targets with `, replaced` (JSON `"replaced": true`).

### 2. A depth budget

`[limits].max-depth` (default **2**) bounds the longest introduction chain.
A library at depth 5 with 40 transitive jars is not a dependency, it is an
entanglement. The budget is a hard error — no exemption mechanism, because
exemptions are how budgets die.

The intended answer to a breach is structural: swap the library for a smaller
one, exclude a subtree, or consciously raise the budget. `jeno tree` renders the
depths; `jeno why <id>` shows every path that introduces an artifact. Both mark
artifacts whose classes are part of the explicit `[deps-api]` closure with
`, api` in human output and `"api": true` in JSON. API edges are marked too:
tree prints `api` before the child line, while `why` renders `--api->`; JSON adds
`apiChildren` to tree nodes and `pathEdges` to why paths.

### 3. Two scopes, one graph

Dependency sections all name the dependency first, then the qualifier:

```text
[deps]       production
[deps-dev]   test-only
[deps-api]   direct deps whose types are part of this library's exported API
```

Dots are deliberately not used for these semantic qualifiers. The old
repository tables (`[deps.<repo>]`, `[deps-dev.<repo>]`) have been removed;
repository selection is a value fact (`repo:version`), not a table shape.

`[deps-dev]` resolves into the same `jeno.lock`, but never reaches the compile
classpath, `jeno run`, `jeno package`, `jeno bundle`, or a **published
descriptor**. Production use wins: an artifact reachable from both scopes is
main.

A library can also mark a direct dependency as part of its exported API:

```toml
[deps]
"org.slf4j:slf4j-api" = "2.0.18"

[deps-api]
"org.slf4j:slf4j-api" = "2.0.18"
```

`[deps-api]` is a marker, not a second declaration: its entries must repeat an
exact `[deps]` id/value, and `[deps]` must appear first in the file. Consumers
then get that dependency (and only its own explicitly exported API closure) on
the compile classpath; ordinary transitive implementation dependencies stay
runtime-only. Maven POMs do not encode this distinction, so POM dependencies are
never guessed as exported API.

A native dependency from another Jeno repository can be absolute, so a published
descriptor does not need the publisher's local `[repos]` alias:

```toml
[deps]
"jujin8/freeway-commons" = "https://dzb.github.io/freeway/@2.0.2"
```

The native key is `group/name`; the final `@version` is a semver selector and
the URL before it is the Jeno repository base. The actual grouped layout is:

```text
https://dzb.github.io/freeway/jujin8/freeway-commons/2.0.2/
  freeway-commons-2.0.2.jeno.toml
  freeway-commons-2.0.2.jar
  freeway-commons-2.0.2.sha256
```

The old bare version form remains a sibling of the descriptor's actual
repository and is what makes a repository mirrorable. The `.jar` URL form is
still a bare leaf, not this native-source form.

A dependency hosted in a private Maven repository can use the same portable
absolute-source idea without putting credentials or a repository alias in the
descriptor:

```toml
[deps]
"com.acme:private-lib" = "maven:https://nexus.example/repository/@1.2.3"
```

The key remains Maven's `group:artifact` for a Maven source; the URL is a network
Maven base. `maven:local:` is intentionally rejected in a descriptor because a
published dependency must be replayable on another machine. This is read-side
compatibility only: Jeno never publishes Maven coordinates or POMs.

In Jeno's own manifest JUnit is a main dependency because `JenoTestFork` (part of
the production CLI surface) compiles against the JUnit Platform API. Packaging
metadata in `[toolchain]` marks those same artifacts as test machinery, so
`jeno bundle --toolchain` ships them under `lib/toolchain/` instead of merging
them into the launcher jar.

`jeno test` injects its built-in JUnit toolchain only when the lock closure does
not already contain `org.junit.jupiter:junit-jupiter-api`. Declaring that API
(including through the `org.junit.jupiter:junit-jupiter` aggregator) means the
project owns the JUnit version, so `[deps-dev]` must also include
`org.junit.platform:junit-platform-launcher` and
`org.junit.jupiter:junit-jupiter-engine` at matching versions — the aggregator
does not bring in the launcher. If the project-owned runtime is incomplete,
`jeno test` reports the missing class and the artifacts to add instead of only
exposing a raw linkage error.

## Quick start

```bash
jeno init                      # skeleton jeno.toml
jeno add "org.slf4j:slf4j-api" 2.0.18
jeno lock                      # resolve, download into ${XDG_CACHE_HOME:-~/.cache}/jeno/store, pin remote sha256
jeno build                     # javac against declared deps only (resources-only modules copy too)
jeno test                      # forked JVM: @JenoTest + JUnit Jupiter
jeno run com.example.App
jeno cache purge --dry-run     # destructive: shows store/sources; --yes actually deletes
```

### Coverage (`jeno coverage`)

Jeno does not embed a coverage engine, but it provides a native `jeno coverage`
command driven by the `[coverage]` section in `jeno.toml` (agent jar, JaCoCo CLI
jar, exec/report paths and integer line/branch thresholds). The command runs the
tests with the agent attached (or `--skip-tests` to reuse `target/jacoco.exec`
from a previous `jeno test`), generates XML/CSV/HTML with the configured JaCoCo
CLI, parses the XML counters natively and enforces the gate:

```toml
[coverage]
agent = "tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar"
cli = "tools/jacoco/org.jacoco.cli-0.8.16-nodeps.jar"
minLines = 80
minBranches = 72
```

```bash
jeno build                       # compile target/classes
jeno coverage                    # runs tests, writes reports, enforces the gate
jeno coverage --skip-tests       # reuse target/jacoco.exec (e.g. after jeno test)
# reports: target/coverage/jacoco.xml, jacoco.csv and html/index.html
```

CI runs `jeno test` followed by `jeno coverage --skip-tests` as a required gate
before any release; this repository requires >= 80% line and >= 72% branch
coverage. `scripts/coverage.sh` is kept as a thin compatibility wrapper that
calls `jeno coverage`. `[test].jvmArgs` / `[test].env` remain available for
attaching any other external test tool.

### CI: install and cache (`setup-jeno`)

For repositories consuming a released jeno, the composite action at
`.github/actions/setup-jeno` installs the CLI and caches the content-addressed
store keyed by `jeno.lock`:

```yaml
- uses: actions/setup-java@v5
  with:
    distribution: temurin
    java-version: '25'
- uses: dzb/jeno-cargo/.github/actions/setup-jeno@v0.3.24
  with:
    version: 0.3.24         # or latest
    cache: true
- run: jeno lock --check && jeno build && jeno test
```

The action adds `~/.jeno/bin` to `PATH`, exposes `jeno-path` and `cache-hit`
outputs, and restores `~/.cache/jeno/store` (or legacy `~/.jeno/store`) for
faster `jeno lock`/`build`/`test` runs.

### Migrating from Maven

```bash
cd your-maven-project
jeno init --pom                # translate pom.xml; local/Central parents and BOMs; [java] from Maven properties
```

The translation is a **reviewed migration, not an import**: properties are
resolved into literal versions, `<scope>test</scope>` lands in `[deps-dev]`,
`dependencyManagement` supplies missing versions, classified dependencies are
kept as `"group:artifact:classifier" = "version"` (Maven's `test-jar` maps to
`:tests`), and anything Jeno cannot express — snapshots, `system`/`import`
scopes, unresolved properties — is **printed as a note instead of silently
dropped**. The generated file is validated before it is written.

Maven `<type>test-jar</type>` dependencies are supported as the `tests`
classifier jar (`artifact-version-tests.jar`) with the producer's main POM as
metadata. Just like Maven, the producer's test-scoped dependencies are not
transitive: declare any test-runtime dependencies the shared test helpers need
in the consumer's `[deps-dev]` as well.

### Sharing a library

```bash
jeno publish gh:acme/widget
# → released acme/widget@v1.2.0 (3 assets)
#   share it with:
#     jeno add "widget" gh:acme/widget@v1.2.0
```

### Sharing test fixtures (`--test-jar`)

A library can also ship its compiled tests and test resources so other projects
can reuse its test helpers:

```bash
jeno package --test-jar                  # builds ...-tests.jar beside the main jar
jeno publish --test-jar gh:acme/widget   # uploads the companion with the triple
```

`jeno publish --test-jar` adds `<name>-<version>-tests.jar` and
`<name>-<version>-tests.sha256` beside the main triple (it uploads what
`jeno package --test-jar` built — publish never builds). The main descriptor is
unchanged, so older jeno clients still read the main artifact. Consumers request
the companion from `[deps-dev]` only:

```toml
[deps-dev]
"widget:tests" = "gh:acme/widget@v1.2.0"   # or "mine:1.2.0", or "https://repo.example/@1.2.0"
```

The key is the native coordinate (`group/name`, or a bare name) followed by
`:tests`; the value uses the same native shapes as the main dependency (gh:,
a named Jeno repository, or an absolute native source). The tests jar and the
main jar of the same version are both placed on the test classpath. Like Maven's
test-jar, the producer's `[deps-dev]` dependencies are not transitive: declare
any test libraries the shared helpers need in the consumer's `[deps-dev]` too.

Consumers get the facts, not a README:

```bash
$ jeno info "acme:widget"
acme:widget@1.2.0
  A tiny reactive widget toolkit
  homepage: https://github.com/acme/widget
  license:  Apache-2.0
  java:     21+
  deps:     org.slf4j:slf4j-api@2.0.18
  origin:   gh:acme/widget
  source:   https://github.com/acme/widget/tree/v1.2.0

fetch the tree: jeno info "acme:widget" --source
```

`--source` unpacks the source tree at the **exact tag the lockfile pins**. Jeno
never publishes a `-sources.jar`: Go and Cargo never split source from
artifact, and a sources jar is a patch for Java's binary-first distribution,
not a capability. What matters is that source is *addressable* — and the
lockfile already carries the tag. (Central dependencies, published by a
binary-first ecosystem, still fall back to the publisher's own sources jar.)

## Publishing: no registry

There is no Jeno registry, and no center it knows about. **A repository is a URL.**

Native coordinates are `group/name` when `[project].group` is set; an unscoped
legacy project keeps the bare-name form. A group is a logical namespace, not a
URL and not necessarily a reverse-DNS id: `jujin8/freeway-commons` is valid.
Within one resolved closure the coordinate is the identity, so the same short
name in different groups can coexist; the same coordinate from two sources is a
hard conflict. Native descriptors carry hard dependencies only (no Maven-style
exclusions, optional flags, or platform classifiers), so a conflicting native
transitive must be changed at its source rather than excluded by the consumer.

A published remote `name@version` is immutable: re-uploading byte-identical files
is an idempotent no-op, but different bytes under the same version are refused.
Bump the version instead of replacing a coordinate that existing locks pin. A
`local:` target is a development vendor/staging directory and remains replaceable.
`--dry-run` is side-effect-free and does not contact the target; remote
immutability is enforced by the real publish.

Publishing is uploading three files where a URL can reach them:

```
mylib-1.2.0.jar
mylib-1.2.0.jeno.toml     ← the descriptor: its own deps, java requirement, identity
mylib-1.2.0.sha256
```

With `--test-jar`, two companion files travel beside them in the same version
directory / GitHub release: `mylib-1.2.0-tests.jar` and
`mylib-1.2.0-tests.sha256`.

The layout is [SPEC.md](SPEC.md) §7; an explicitly Maven-layout target is
refused because Jeno writes no POM.

| Where | Consumed as | How it is published |
|---|---|---|
| GitHub Releases | `gh:owner/repo@v1.2.3` | `jeno publish gh:owner/repo` |
| ~~Gitee Releases~~ | 已移除:附件匿名下载需令牌,违反零配置;用裸 URL 或自建主机 | — |
| **your own host** — Jeno layout (default) | `[repos.mine]` `url = "https://my.host/"` (or a literal private-network `http://192.168.x.x/`, with a warning) + `"jujin8/lib" = "mine:1.2.3"` | `jeno publish mine` (or the full URL) — grouped native layout |
| **your own host** — Maven layout (explicit) | `[repos.corp]` `type = "maven"`, `url = "https://nexus.corp/"` + `"com.corp:lib" = "corp:1.2.3"` | readable by Jeno, but **not a publish target**: Jeno writes no POM. Publish the layout with your own tooling, or use the Jeno layout |
| a local directory | `[repos.vend]` `url = "vendor"` | `jeno publish local:vendor` (writes the triple in place) |
| any static server | a bare `https://…/x.jar` leaf | upload the jar your way (a leaf carries no descriptor, so it is not a `publish` target) |

The Jeno-native layout is the default and the shortest one: `jeno publish mine`,
where `[repos.mine]` declares its URL (and may omit `type`), writes
`[<group path>/]<name>/<version>/<name>-<version>.{jar,jeno.toml,sha256}`.
Set `[project].group` to namespace a public artifact; dots in the group become
directory separators, so group `jujin8` and name `freeway-commons` publish under
`jujin8/freeway-commons/`. An unscoped legacy project keeps the two-level layout.
An explicitly Maven-layout target is **refused**: Jeno generates no POM, so
neither Jeno nor Maven could read the triple back. Maven repositories remain
readable (`[repos.<name>] type = "maven"`); publishing into one needs a POM
generator, which Jeno does not have. A dependency names its repository in the
value (`corp:1.2.3`); repository-group tables such as `[deps.corp]` are no longer
accepted.

When upgrading an existing manifest, add `type = "maven"` to structured
`[repos.<name>]` entries that are Maven. Omitting `type` now means the native
Jeno layout. Old string repository declarations were removed; only structured
`[repos.<name>]` tables are accepted.
`gh` is a reserved name — the `gh:` prefix wins, so a repository cannot take it.
`JENO_PUBLISH_TOKEN` adds a bearer token when the Jeno-layout host wants one.
Read credentials are separate and never belong in a manifest or lock. Configure
them per host in `${XDG_CONFIG_HOME:-~/.config}/jeno/credentials.toml`:

```toml
[hosts."nexus.example"]
token-env = "NEXUS_TOKEN"

[hosts."github.com"]
token-env = "JENO_GITHUB_TOKEN"

# HTTP Basic, common for Nexus/Artifactory
[hosts."artifactory.example"]
username-env = "ARTIFACTORY_USER"
password-env = "ARTIFACTORY_PASSWORD"
```

`token-env` keeps the secret in the environment; a literal `token` is accepted
for local tooling. A host key may include `:port` (for example
`[hosts."nexus.example:8443"]`) to scope a token to one endpoint. The same table
authenticates descriptor, jar, POM, index and version-metadata reads, including
private GitHub Release assets; when `JENO_PUBLISH_TOKEN` is absent it is also the
fallback for authenticated PUT/readback. The file is machine configuration, not a
reproducible artifact fact, so it is not copied to descriptors or `jeno.lock`.

A source mirror can be configured without editing descriptors:

```toml
# ${XDG_CONFIG_HOME:-~/.config}/jeno/mirrors.toml
[mirrors]
"https://origin.example/" = "https://mirror.example/"
"https://federated.example/freeway/" = ["https://mirror-a.example/freeway/", "https://mirror-b.example/freeway/"]
```

The logical URL still enters `jeno.lock`; only the download endpoints are
rewritten. A string value is one mirror, an array is an ordered fallback list.
The longest matching prefix wins. This applies to descriptors, jars, POMs,
indexes, version metadata and GitHub Release assets, and is never written into
a published descriptor or lock.

A bare network/local publish target is interpreted as the default Jeno layout;
Maven must be declared explicitly with `type = "maven"` (or `maven:<declaration>`
for a write target, which publish then refuses because it writes no POM).
For a private-network cleartext repository, bind the exception to that repository:

```toml
[repos.mine]
type = "jeno"
url = "http://192.168.1.39:8080/repo/"
insecure = true
```

`insecure = true` permits the token over that one plain-HTTP destination. It is
accepted only for `type = "jeno"` + a literal private-network `http://` URL;
HTTPS needs no opt-in, and the process-wide `JENO_ALLOW_INSECURE_TOKEN=1` remains
a legacy escape hatch.

Before publishing, run the local preflight:

```bash
jeno verify
```

It checks that every direct declaration still matches `jeno.lock`, that the
lock's remote jar and metadata bytes are still present and hash-correct in the
store (local-repository rows only need their live file to exist), and that a
complete `target/dist` publish triple or bundle `SHA256SUMS` is
internally consistent (a package-only jar is skipped as not prepared; a partial
triple or a bundle directory without `SHA256SUMS` still fails). It never
resolves, downloads or modifies project files.

Publishing accepts only targets Jeno can read back — a GitHub release, a Jeno
layout over HTTPS, or a Jeno layout on disk. GitHub gets native upload because
its release API is stable and public; everything else is the three files over a
plain PUT followed by a GET read-back of every file.

PUT is deliberate, not an implementation accident. The final artifact URLs are
deterministic, PUT is idempotent, and a retry cannot create duplicates or make
the server choose a different name. POST would require a host-specific upload
endpoint, multipart field names and response parsing; that is a narrower,
non-portable contract. WebDAV servers, nginx `dav_module`, Apache `mod_dav` and
object-storage gateways accept PUT. A plain static server accepts neither PUT
nor POST, so it remains read-only. A POST-only host can front the repository
with a PUT-capable gateway.

The descriptor travels with the jar, so a published library is a **full
citizen**: its dependencies participate in the consumer's closure and depth
budget exactly like a direct dependency. A bare jar with no descriptor is a
leaf.

Because a repository is just a URL, moving a library — from GitHub to your own
server, from a company registry to a mirror — changes one `[repos.<name>]`
entry. If a published descriptor contains an absolute cross-repository source,
add a machine-level `mirrors.toml` mapping for that source as described above;
no account migration and no re-publishing under a new namespace are required.

Determinism does not depend on the host. `jeno.lock` pins **two** digests per
remote artifact — the bytes and the metadata. A release asset can be deleted,
replaced, or served from a different CDN; the lockfile still defines what is
correct, and a mismatch is a hard failure. Local-directory artifacts are live
path sources instead: v5 rows must omit both digests and pair a local
repository source with a `file:` URL (the reader rejects digest fields or a
local source without a `file:` URL). Builds read the current file, local metadata is never
copied into the store, and repackaging a local jar does not rewrite any
consumer's lockfile. Use a remote repository when the lockfile must attest
exact bytes.

Lock format v5 builds on v4: it omits digests for local-repository rows. (v3
made the native layout the default in the `source` field and marked Maven
explicitly; v4 added `processor = true` for the `[build].processors` closure,
with scope staying independent.)

```toml
source = "https://dzb.github.io/freeway/"       # Jeno layout
source = "local:../vendor"                      # Jeno layout, local transport
source = "maven:https://nexus.corp/repository/" # Maven layout
source = "maven:local:../maven-vendor"          # Maven layout, local transport
```

v1/v2 lock files are migration-only input. v3/v4 locks remain readable: v3
locks are usable when the project has no `[build].processors`, and v4 local
rows keep their old digest-pinned behavior until relocked. The writer always
emits v5 and the v5 file never contains `jeno:`. Older readers that only know
v4 reject v5 with `lockfile version 5 is newer than this jeno supports`.
`jeno build`/`test` check only the
processor roots; `jeno tree`/`verify` validate the full processor closure.
`tree` may fetch missing parent/BOM metadata; `verify` is offline and reads only
locked rows plus the store's URL cache, reporting `unverified` (exit 1) rather
than a false match when that cache is incomplete. Regenerate an old lock with
`jeno lock`.

## Self-hosting

Jeno builds itself, and freeway (the framework Jeno is built on) is built by Jeno too.

```
        ┌──────────────────────────────────────────────┐
        │  v(n) compiles → tests → packages → publishes v(n+1)
        └──────────────────────────────────────────────┘
```

The lifecycle is explicit steps, and that is deliberate: **Jeno has no release
lifecycle command.** `jeno release` exists, but it only uploads an installer that
`jeno bundle` already produced — it never builds, tests or bundles implicitly.
Deciding when to run those steps, what to name the release, and where to upload
it remains a project's CI job.

```bash
jeno lock && jeno build && jeno test   # verify the code under test
jeno bundle --toolchain              # assemble Jeno's installable distribution
jeno release --sign gh:dzb/jeno-cargo --notes-file notes.md  # CI decides to tag/publish
```

**Bootstrap discipline** (the part that actually matters). CI compiles the tree
with `javac` against `vendor/`, then every later step — lock, build, test,
bundle — runs that freshly compiled `jeno`, not a previously installed one. The
artifact must reflect the code under test: a change to the build itself
(generating the version resource, a new javac flag) cannot be executed by a
tool that predates it, and running the old tool silently makes every such
change land one release late. (Recorded in [REMINDS.md](REMINDS.md) §2.)

The one compatibility question a previous release *could* answer — "does the
shipped `jeno` still read this `jeno.toml`?" — is answered by the release
checklist rather than by CI: the format is a closed schema and the reader is
versioned with it.

Version numbers are declared **once**, in `jeno.toml`. The build derives them into
`META-INF/jeno/version.properties` and the jar manifest; the running binary reads
the resource. No version string is hand-maintained in source.

## The distribution

```
jeno-<version>/
├── bin/jeno                       POSIX launcher
├── bin/jeno.cmd                   Windows launcher
├── lib/
│   ├── jeno-<version>.jar         jeno + freeway + slf4j, one uber-jar
│   └── toolchain/               junit — loaded only by the forked test JVM
├── install.sh
├── uninstall.sh
└── SHA256SUMS
```

One jar. freeway is Jeno's skeleton, not a dependency a user could swap — so it
is merged in, not shipped beside. The test toolchain is separate because a
production run never loads a single byte of it.

`jeno bundle` assembles that directory and a `tar.gz` for `curl | bash`; it needs
`[project].main` and targets the JDK from `[java].version` (or the build JDK).
`install.sh` verifies `SHA256SUMS` and swaps `lib/` and `bin/` through a staging
directory; `install.ps1` is the Windows equivalent. Both leave
`${XDG_CACHE_HOME:-~/.cache}/jeno/store` (your entire dependency cache) untouched;
`uninstall.sh` removes the install. Artifacts named
in `[toolchain].jars` ship only with `bundle --toolchain`, under
`lib/toolchain/`. `jeno upgrade` (alias `jeno update`) upgrades in place and
takes effect on the next invocation.

Jeno's own release tarball is signed: each release carries
`jeno-{version}.tar.gz.minisig`, `install.sh.minisig`, `install.ps1.minisig`
and `minisign.pub`. Verify manually before installing (required for the first jump from
0.3.9 or earlier, whose old `jeno upgrade` only checks sha256):

```bash
minisign -V -P "$(tail -1 minisign.pub)" \
  -m jeno-{version}.tar.gz -x jeno-{version}.tar.gz.minisig
```

The key id is documented in [RELEASE.md](RELEASE.md); compare the fingerprint
out of band. 0.3.10+ `jeno upgrade` verifies the tar's and, on Windows, the
`install.ps1`'s minisign signature (embedded key `32E14D9E14549456`) plus sha256;
the standalone Windows bootstrap `install.ps1` still verifies sha256 only (Windows
has no minisign/Ed25519 dependency).

## Commands

A few everyday shapes; `jeno --help` prints the command list, and
[SPEC.md](SPEC.md) §6 is the contract (arguments, exit codes, workspace
strategy, JSON fields).

```sh
jeno init
jeno add "org.apache.logging.log4j:log4j-api" 2.25.4
jeno lock
jeno build && jeno test
jeno run                          # [project].main, or: jeno run app.Main -- args…
jeno package --uber
jeno bundle
jeno classpath --test
jeno audit
jeno doctor
jeno verify
jeno publish gh:owner/repo

# applications: installer + bootstrap
jeno bundle
jeno release --dry-run                  # show the URLs it would upload
jeno release local:../releases         # or gh:owner/repo / https://host/
jeno release http://192.168.1.39:8080/upload/  # literal private IP only
curl -fsSL https://host/app/install.sh | bash
```

### Named Jeno repository discovery

A named Jeno-native repository may publish a per-artifact version index:

```text
<base>/<group path>/<name>/index.jeno.toml
```

```toml
schemaVersion = 1
name = "widget"
versions = ["1.0.0", "1.1.0", "1.2.0"]
```

`jeno publish` updates this file after a successful named-repository upload.
It is discovery metadata only: it is not part of the release triple, not
included in `jeno.lock`, and never overrides a descriptor or sha256.

With a declared repository:

```toml
[repos.mine]
url = "https://repo.example/"
```

version discovery is explicit about the repository:

```bash
jeno add widget --repo mine
jeno outdated
```

`outdated` reads `<base>/<group path>/<name>/index.jeno.toml` for named Jeno artifacts. If
the index is missing, the row is reported as `not checked`; build and lock never
fail because an index is absent. Global cross-repository search remains a
separate catalog feature and is intentionally not implied by this index.

### Signing a release

`jeno release` is unsigned by default. Pass `--sign` to opt into
[minisign](https://jedisct1.github.io/minisign/) signing:

```bash
minisign -G                         # interactive: encrypted key + .pub
minisign -G -W                      # CI/automation: unencrypted key (treat it as a secret)
export JENO_MINISIGN_KEY=~/.minisign/minisign.key
export JENO_MINISIGN_PUBKEY=~/.minisign/minisign.pub   # optional; derived if omitted
jeno bundle
jeno release https://my.host/                         # unsigned
jeno release --sign https://my.host/                  # signed; requires the key
# LAN: jeno release http://192.168.1.39:8080/upload/ (plain http, private IP only)
```

`JENO_MINISIGN` points at the binary (default `minisign`). Only `--sign` releases
carry `<tar>.minisig`, `install.sh.minisig`, `install.ps1.minisig`,
`release.json.minisig` and `minisign.pub`; their bootstrap embeds the public key,
verifies the tar's signature after the sha256 check, and refuses to install if
minisign is missing or the signature is wrong. Unsigned releases check sha256
and print a warning; on Windows that fallback still executes the downloaded,
unsigned `install.ps1`. A host can still alter the installer and key together:
check the key fingerprint from this README or the release tag out of band — a
signature proves the artifact came from that key, not that the host is honest.

Unknown arguments are usage errors (exit 2), never silently ignored. `--` ends
Jeno's own options: after it, arguments belong to the command — for `run`, to the
program (`jeno run app.Main -- --offline` passes `--offline` through).

`--locked` is a run-level release switch: it disables workspace
`target/classes` substitution and makes `jeno.lock` + the store the only byte
source for build/test/run/classpath/package/bundle/verify and for the local
markers shown by info/tree/why. Put it before or after the command:

```bash
jeno --locked verify
jeno --locked build
jeno --locked package
```

### Output and colour

Human output adapts to the destination. A terminal gets colour, check marks and
a grouped help page; status lines keep their historical plain text when stdout
is piped, so scripts do not need to parse ANSI escapes. `--json` has the
long-form alias `--format=json`; `--format=text` switches back. These output
flags may appear before the command or in the command's own flag region; when
both JSON and text are requested, `--format=text` wins.

```bash
JENO_COLOR=always jeno --help   # force colour
JENO_COLOR=never  jeno build    # force plain text
NO_COLOR=1       jeno doctor   # the conventional opt-out
```

`JENO_COLOR` accepts `always`, `never`, or the default `auto`. `jeno doctor`,
`jeno tree`, lifecycle status lines and errors use the same palette; completion
lines also include elapsed time on a terminal. Commands that support `--json`
keep stdout as one pure JSON document regardless of the colour setting;
diagnostics still go to stderr.

### Agent command catalog

Machine-discovery starts with one document:

```bash
jeno --json --help
jeno --json verify --help    # one command descriptor
jeno --json --version
```

The catalog is generated from each command's declared capabilities, not a
second hand-maintained list. Every entry states whether JSON output is already
supported, whether the command can use the network, which scopes it writes, its
workspace mode, destructive/confirmation flags, and whether it passes arguments
through to a program:

```json
{
  "schemaVersion": 2,
  "kind": "commandCatalog",
  "commandCount": 23,
  "commands": [
    {
      "name": "verify",
      "supportsJson": true,
      "network": "never",
      "writes": [],
      "workspace": "aggregate",
      "passThrough": false
    }
  ]
}
```

`run` is the one deliberate `supportsJson: false` command: its stdout, stderr,
and exit code belong to the child program. `jeno --json run ...` returns a
structured `JSON_UNSUPPORTED` error; `jeno run app --json` passes `--json` to the
program because everything after the target is the program's.

`jeno info --json` is the consumer-facing artifact export (local-repository rows
omit `sha256`/`metaSha256` because their files are live):

```json
{
  "artifact": {
    "id": "acme:widget",
    "coordinate": "acme:widget",
    "group": "acme",
    "artifact": "widget",
    "version": "1.2.0",
    "sha256": "...",
    "metaSha256": "..."
  },
  "provenance": {
    "source": "gh:acme/widget",
    "layout": "github-release",
    "metadata": {"kind": "descriptor", "path": "...", "sha256": "..."},
    "jar": {"path": "...", "local": false}
  },
  "descriptor": {
    "license": "Apache-2.0",
    "javaVersion": 21,
    "dependencies": [{"id": "org.slf4j:slf4j-api", "version": "2.0.18", "api": false}]
  },
  "context": {"scope": "main", "depth": 1, "local": false},
  "source": {"page": "...", "archive": "...", "fetched": false}
}
```

This is the node-level contract for downstream tools: hashes and provenance are
artifact facts, while `scope`, `depth`, and local substitution stay under
`context`. `info --source --json` currently returns a structured
`JSON_SOURCE_UNSUPPORTED` error; local metadata export does not write a source
tree.

Artifact-producing commands expose the same module envelope. In single-project
mode `modules` has one entry; at a workspace root it has every module in
dependency order. Each module entry contains an optional `result` object:

```json
{
  "kind": "commandResult",
  "command": "package",
  "status": "ok",
  "modules": [
    {
      "module": ".",
      "status": "ok",
      "result": {
        "artifacts": [
          {
            "kind": "jar",
            "variant": "plain",
            "path": "/abs/project/target/dist/demo-0.1.0.jar",
            "sha256": "...",
            "bytes": 1234
          }
        ]
      }
    }
  ],
  "summary": {"modules": 1, "passedModules": 1, "failedModules": 0}
}
```

`build` reports a `classes` artifact; `package` reports a jar (plain or uber);
`bundle` reports a `bundle-directory` plus the `tar.gz` archive; `clean` reports
the removed paths, byte counts, and file counts.

Mutation commands report the actual project change:

```json
{
  "command": "add",
  "mode": "mutate",
  "dependency": {"id": "com.example:lib", "value": "1.0.0"},
  "manifest": "/abs/project/jeno.toml",
  "lock": "/abs/project/jeno.lock",
  "artifactCount": 1,
  "lockUpdated": true
}
```

`init --json` reports `mode=project|pom|workspace`, the written file, whether it
overwrote an existing file, project identity or workspace module list.
`add --json <name> --repo <repo>` is discover mode for a named Jeno repository:
it returns `{mode:"discover",repository,name,versions[],lockUpdated:false}` and
never edits the manifest. Without `--repo`, a no-value `add --json` still returns
`JSON_DISCOVERY_UNSUPPORTED`; pass an explicit version for the mutation contract.
`remove --json` reports the removed id and updated lock.
`upgrade --json --check` reports `currentVersion`, `latestVersion`,
`updateAvailable`, `checkOnly`, and never downloads or installs.

`test --json` keeps console test output off stdout and returns the summary plus
the JUnit XML paths:

```json
{
  "command": "test",
  "status": "failed",
  "exitCode": 1,
  "modules": [{
    "module": ".",
    "status": "failed",
    "exitCode": 1,
    "result": {
      "tests": 2,
      "passed": 1,
      "failed": 1,
      "skipped": 0,
      "reportFormat": "junit-xml",
      "reportsDir": "/abs/project/target/test-results",
      "reportFiles": ["/abs/project/target/test-results/TEST-demo.Tests.xml"]
    }
  }],
  "diagnostics": [{"code": "TEST_FAILED"}]
}
```

See [docs/agent-workflows.md](docs/agent-workflows.md) for the complete
discovery and golden-path recipes.

Publishing and releasing have side-effect-free dry-run plans:

```bash
jeno --json publish --dry-run local:../repo
jeno --json release --dry-run local:../releases
```

`publish --dry-run` reports the existing jar plus the descriptor/checksum it
would write and the URLs it would upload. `release --dry-run` reports the
installer, generated files, signing mode, and would-upload URLs. Neither writes
`target/dist`, creates the remote target, signs a file, or performs a network
request.

`--offline` is target-aware for the publish path: no target and
`local:` targets are allowed; `gh:` and remote Jeno targets return structured
`OFFLINE_FORBIDDEN` before upload. Remote release targets follow the same rule.

The current JSON commands are `tree`, `outdated`, `audit`, `doctor`, `verify`,
`lock` (both normal locking and `--check`), `why`, `classpath`, `info`, `cache`
(including `dir`, `size`, `prune`, and `purge`), `build`, `package`, `bundle`,
`clean`, `init`, `add`, `remove`, `upgrade`, `publish`, `release`, and `test`.
Their root objects all carry:

```json
{
  "schemaVersion": 2,
  "kind": "commandResult",
  "command": "verify",
  "status": "ok",
  "exitCode": 0,
  "dryRun": false,
  "offline": false,
  "diagnostics": []
}
```

`doctor`, `verify`, and `lock --check` also expose a stable `checks[]` or
module report with machine `id`, `status`, and message fields. Workspace-mode
results are one document with a `modules[]` array and a summary, never several
concatenated JSON documents.

Deliverables moved: `dist/` is now `target/dist/` (it is build output, and
`jeno clean` removes the whole `target/` tree). Scripts that read `dist/` need
one edit; an existing `dist/` is no longer read and `publish` tells you so.


### Migrating from old project names

Current Jeno only reads `jeno.toml`, `jeno.lock`, and `jeno.ws.toml`. It does **not**
fall back to files from the previous name. Diagnose a checkout with:

```bash
jeno doctor
```

At a workspace root it checks every module; elsewhere it checks the current
project. It reports legacy names, missing manifests/locks, malformed files and
unwritable XDG roots without resolving dependencies or touching the network.
Migration errors name the `mv` command to run, then `jeno lock`.

### Local workspaces

`jeno.ws.toml` lists the modules (`[ws] modules = [...]`) and optional workspace
root tasks (`[ws.tasks]`). It can be committed for CI, generated with
`jeno init --ws` (scanning module directories or taking explicit paths), or
supplied explicitly through `JENO_WS_FILE` / `-Djeno.ws.file` (the workspace root
is the file's parent directory). At the root, `jeno run <task> [args...]` runs a
`[ws.tasks]` shell command with `JENO_WS_ROOT` and `JENO_WS_FILE` set — a single
entry point for whole-repository gates. Inside a workspace, a lock row whose id
is one of those modules resolves to that module's `target/classes` instead of
the store jar, and a root directory runs `lock` / `build` / `test` / `package` /
`bundle` / `clean` once per module in dependency order (`--module <path>` narrows
it to one; `--jobs N` / `-j N` runs independent modules in parallel following
the dependency DAG). A root refuses `jeno init` / `init --pom` (it must not
become a project), and commands that act on one project — `add`, `remove`, `run`
(without a matching workspace task), `info`, `tree`, `why`, `classpath`,
`publish`, `audit`, `outdated` — require `--module` there.

The substitution happens where the classpath is assembled, so it is visible to
`jeno build`, `jeno test`, `jeno run` and `jeno classpath`; the lockfile itself is
unchanged. For CI/release checks, `--locked` turns substitution off for the whole
invocation, so a stale local module cannot hide a missing published artifact.
The file format is [SPEC.md](SPEC.md) §5; the design record, including why
`publish` is unaffected, is in [docs/workspace-design.md](docs/workspace-design.md).

## Where the truth lives

| File | Role |
|---|---|
| [SPEC.md](SPEC.md) | the contract: file formats, CLI, artifact layout; wins on conflict |
| [DESIGN.md](DESIGN.md) | the reasons: decisions, alternatives, architecture, budget |
| [RELEASE.md](RELEASE.md) | how Jeno itself is released (pipeline details) |
| [REMINDS.md](REMINDS.md) | deliberate tradeoffs, with cost and re-decision trigger |
| [docs/comparison.md](docs/comparison.md) | historical survey of other package managers |
| [docs/history-0.2.md](docs/history-0.2.md) | release-by-release history |

## Design notes

Jeno is built on four rules, visible throughout
[DESIGN.md](DESIGN.md):

- **Zero runtime dependencies** beyond the Freeway framework it is built on —
  which itself has none. No plugin system, no bytecode weaving, no scanning.
- **Closed schemas.** `jeno.toml`, the descriptor and `jeno.lock` each accept
  exactly one shape. A misspelled `[dep]` is an error, never a silently empty
  table. Unknown keys fail.
- **Every fact has one owner.** The lockfile owns bytes; `jeno.toml` owns rules;
  the descriptor owns published facts. Nothing is duplicated and nothing is
  guessed — including the version, which exists in source exactly zero times.
- **Next-action errors.** Resolver, decoder and store speak in what to do next
  ("run jeno lock", "align the versions, or pin one in [overrides]"), not in
  stack traces.

[SPEC.md](SPEC.md) is the formal contract: file grammars, CLI behaviour, artifact
layout and the Maven decoding scope. [REMINDS.md](REMINDS.md) records
the deliberate tradeoffs — each with its cost and the condition that should
make someone re-decide.

## Status

**Self-hosting end to end.** Jeno builds, tests, packages, publishes and
upgrades itself, and builds every freeway module in CI. The test suite is green
on every push that touches code — the badge above tracks the release. JUnit XML
reports and local multi-module workspaces are implemented; the remaining known
gaps are tracked in [REMINDS.md](REMINDS.md) and the release notes. A
repository-local `index.jeno.toml` now covers named Jeno version discovery;
a global cross-repository catalog remains deliberately deferred until there is
an ecosystem worth indexing.

## License

Apache 2.0.
