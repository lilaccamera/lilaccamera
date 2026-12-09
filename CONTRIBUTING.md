# Contributing

How to build Lilac: see "Build from source" in the [README](README.md).

## Make a release (maintainers)

GitHub Actions builds and signs every release; nothing is uploaded by hand.

1. **Set the version** in `app/build.gradle.kts`: raise `versionCode` by one (betas too, or the update will not install) and set `versionName`, for example `0.2.0` for a stable release or `0.2.0-beta.1` for a beta. Commit and push to `main`.
2. **Draft a release** on GitHub with the tag `v` plus the version name (`v0.2.0`, `v0.2.0-beta.1`), targeting `main`. Tick **Set as a pre-release** for a beta, and only for a beta.
3. **Publish it.** The *Release APKs* workflow attaches the files after about 15 minutes:
    - a stable release: `LilacCamera.apk`, `LilacSonyBridge.apk`, `LilacSonyBridge-install.zip`, and `LilacSonyBridge-uninstall.zip`;
    - a pre-release: `LilacBeta.apk` and the same bridge files.

    It stops with an error if the tag does not match the version name, or if the pre-release tick does not match the version (a suffix means beta).
4. **The guide** at lilaccamera.github.io is rebuilt for stable releases only, so it never describes features only a beta has. To rebuild it by hand, run the *Docs site* workflow.

The workflows need these repository secrets: `RELEASE_KEYSTORE` (the keystore, base64), `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`, and `DOCS_DEPLOY_KEY` (a deploy key with write access to `lilaccamera.github.io`). The bridge trusts the release key's certificate by its SHA-256 (`RELEASE_CERT` in `sonybridge/.../BridgeService.kt`); a new release key needs a new value there and a new bridge everywhere.
