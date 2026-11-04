# Changelog

All notable changes to the Mozia Android SDK are documented here. Pre-1.0, a breaking change bumps
the **minor** version. Recommended version for this work: **0.2.0**, unreleased and unpublished.

## [0.2.0] — unreleased

### Breaking

- **Signup now sends the payload the server actually validates.** `SignupParams` changes from
  `(email?, username?, password, data?)` to `(name, email, password, passwordConfirmation,
  deviceInfo?)`. The old shape was rejected with 422 on every call. `LoginParams` becomes
  `(email, password, deviceInfo?)`.
- **The live-query record type no longer exposes `acl`.** A subscriber was being told which other
  app users could read and write a record, and which fields were hidden from whom.
- `MoziaFile.path` is no longer populated: the server does not return storage paths.

### Added

- Optional `acl` on `records.create`, `records.update` and `records.patch`, defaulting to `null`
  and annotated `@JvmOverloads` so already-compiled Java callers keep binary compatibility. Without
  it a record created through an app-user session is owner-scoped and invisible to everyone else.
- `files.download`, which carries the configured app key and session.

### Changed

- `MoziaConfig` documentation no longer describes `appKey` as the REST API key — a secret
  credential that would be readable from any shipped APK.

### Server requirement

Needs a server with the collection permission model (FIX-02B / FIX-02B.1). Reads reach only the
collections explicitly granted to the caller; nothing is granted by default.
