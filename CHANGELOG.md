# Changelog

All notable changes to Jeno are documented in this file.

## [0.3.27] - 2027-01-02

### Changed

- Refresh the vendored Freeway 2.0.9 artifacts to the re-released upstream 2.0.9
  bytes from the GitHub Pages release channel (dependency metadata and JDK 25
  baseline unchanged).

## [0.3.26] - 2027-01-02

### Fixed

- Installers now read the JDK version from `java --version` stdout (falling back
  to `-version`), tolerate `_JAVA_OPTIONS` / `JAVA_TOOL_OPTIONS` preamble lines,
  and fall back to `java.exe` on PATH when `JAVA_HOME` lacks it. This fixes
  `jeno upgrade` reporting `cannot read the Java version` on Windows with JDK 25+.

## [0.3.25] - 2027-01-02

### Changed

- Upgrade the vendored Freeway artifacts from 2.0.2 to 2.0.9 (official GitHub
  Pages release channel), refreshing the standalone POMs, `jeno.lock` and
  distribution documentation.
- Harden the release flow: tag smoke-install now fetches `install.sh` from the
  tag-specific release URL instead of `releases/latest`, avoiding stale-latest
  races and wrong-version installs on re-releases; release runbook and command
  documentation now match the CI preserve/delete/rollback behavior.

## [0.3.24] - 2026-12-29

### Changed

- Lock v5 hardening: local-repository rows must omit `sha256`/`meta-sha256`
  (digest fields or a local source without a `file:` URL are rejected), local
  metadata reads bypass the content-addressed store, and `LockedArtifact`
  digest naming is now `hasDigest()` to avoid colliding with override `pinned`.
- `jeno verify` reports `workspace` and `localRepository` counts separately
  (keeping `local` as their aggregate for compatibility).

## [0.3.23] - 2026-12-29

### Changed

- Local repository dependencies (`local:` and `maven:local:`) are no longer
  digest-pinned in `jeno.lock`. Lock rows keep the coordinate, source, portable
  `file:` URL, depth and scope, but omit `sha256` and `meta-sha256`.
  - `jeno build`, `test`, `run`, `classpath`, `package` and `bundle` read the
    current local file directly, so repackaging a local module jar (timestamps,
    entry order or machine differences) no longer rewrites `jeno.lock` in any
    consumer; `jeno lock --check` stays stable.
  - Local artifacts are no longer copied into the content-addressed store;
    remote artifacts remain sha256-pinned and verified on every use.
  - `jeno verify` checks that local-repository files exist; `jeno info --json`
    omits `sha256`/`metaSha256` for local rows and reads local metadata live.
- `jeno.lock` format is now v5.

### Compatibility

- v3 and v4 lockfiles remain readable. v4 local-repository rows keep their
  previous digest-pinned behavior until relocked.
- Run `jeno lock` once after upgrading to rewrite a v4 lock as v5. Expect a
  one-time lock change removing local `sha256`/`meta-sha256` rows; subsequent
  local repackaging does not change it.
- Older Jeno versions that only support v4 will reject a v5 lock with
  `lockfile version 5 is newer than this jeno supports`.
- Remote dependencies (Central, named network repositories, GitHub releases,
  URL leaves, Maven network sources) remain digest-pinned; do not use a local
  repository when the lockfile must attest exact bytes.

### Verification

- `jeno build` passes.
- `jeno test`: 870 tests passed, 0 failed, 0 skipped.
