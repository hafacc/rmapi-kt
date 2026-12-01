# Releasing rmapi-kt

What the repository owner sets up once, and how rmapi-kt is released after that. rmapi-kt is
developed as the `kotlin` submodule of [rmapi](https://github.com/hafacc/rmapi), whose
workflows in `.github/workflows/` build, release and publish it.

## Once

rmapi's workflows push to this repository with a deploy key: its public half is a deploy key
with write access here, and its private half is rmapi's Actions secret `RMAPI_KT_DEPLOY_KEY`.
A branch rule on `main`, if there is one, has to let that key push.

JitPack needs nothing set up beyond a public repository. It builds a tag the first time
someone asks for it, with `jitpack.yml`, which runs `jitpack/build.sh`: it installs Rust
with the Android targets, cargo-ndk and the NDK, builds the Android library with the Rust
core, and serves it as `com.github.hafacc.rmapi-kt:rmapi-kt:<version>`, beside
`com.github.hafacc.rmapi-kt:rmapi-kt-testing`.

## Each change

Commit and push a change here to a branch, then commit the new submodule commit in rmapi and
open a pull request there, which builds and tests it. Once that merges and rmapi's build of
`main` passes, rmapi moves this repository's `main` to it.

## Each release

Run rmapi's `kt-cut` with the bump. It runs `kt-build` first and stops if it fails, then bumps
`rmapi.version` in `gradle.properties`, dates the changelog, pushes that commit to `main` here
and tags it `<version>`, commits it to rmapi and tags it `rmapi-kt-v<version>` there, and
starts `kt-release`, which creates the GitHub release in rmapi; JitPack builds from the tag
here. `kt-release` refuses a tag that does not name the version in `gradle.properties` at
that tag.

After each release, look the tag up on <https://jitpack.io/#hafacc/rmapi-kt> and read its
build log; asking for the tag there starts the build, so a consumer does not wait on it.
