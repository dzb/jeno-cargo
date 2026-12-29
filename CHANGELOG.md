# Changelog

All notable changes to Jeno are documented in this file.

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
