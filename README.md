<p align="center">
  <img src="guide/images/lilac-icon.svg" alt="Lilac Camera logo" width="96" height="96">
</p>

<h1 align="center">Lilac Camera</h1>

<p align="center">GCam's HDR+ and Sony's own camera features, together on the Xperia XZ1 Compact</p>

<p align="center">Started as a fork of <a href="https://github.com/bjzhou/PhotonCamera">PhotonCamera</a> by bjzhou.</p>

<p align="center">
  <a href="https://lilaccamera.github.io/"><img src="https://img.shields.io/badge/Read%20the%20user%20guide-7550D4?style=for-the-badge" alt="Read the user guide"></a>
</p>

<p align="center">
  <a href="https://lilaccamera.github.io/#get-lilac">Get started</a> ·
  <a href="https://github.com/lilaccamera/lilaccamera/releases">Releases</a> ·
  <a href="https://lilaccamera.github.io/bridge/install/">Sony bridge</a> ·
  <a href="https://lilaccamera.github.io/rom/integration/">For ROM maintainers</a>
</p>

Lilac is a camera app for the Xperia XZ1 Compact (codename *lilac*) on custom ROMs such as LineageOS. It brings together the best of two cameras.

<table align="center">
  <tr>
    <td align="center"><img src="guide/images/readme-camera.svg" width="200" alt="Lilac's camera screen on the Xperia XZ1 Compact"></td>
    <td align="center"><img src="guide/images/readme-slowmo.svg" width="200" alt="A 960 fps slow-motion burst during a recording"></td>
    <td align="center"><img src="guide/images/readme-editor.svg" width="200" alt="Lilac's photo editor on the Xperia XZ1 Compact"></td>
  </tr>
  <tr>
    <td align="center">Camera</td>
    <td align="center">960 fps slow motion</td>
    <td align="center">Photo editor</td>
  </tr>
</table>

### GCam's HDR+

Each photo is merged from a burst of frames, the way Google's camera app does it: less noise, more detail, and skies that keep their colour. Photo, Night and Portrait do this on every ROM; Pro runs GCam's full HDR+ and HDRNet on RAW frames.

### Sony's camera features

Custom ROMs lose these with Sony's camera app. Lilac brings them back:

- 960 fps super slow motion, and 60 and 120 fps video
- SteadyShot and Intelligent Active stabilisation
- Subject tracking with face detection, and laser autofocus
- The two-stage camera key and smile shutter

Lilac contains no Sony code: the calls Sony's camera app makes to the phone's camera system were traced, and Lilac makes the same calls to reach those features the same way.

### Made for the 4.6-inch screen

The camera, the gallery and the editor were designed from scratch for the XZ1 Compact's screen, taking their cues from Sony's current camera app.

### What works where

| What you get | Where it works |
|---|---|
| Photo, Night, Portrait and Video with multi-frame merging | any lilac ROM on Android 11 or newer |
| Sony's face and subject tracking, laser focus, camera key | any lilac ROM (tested on sunplex07's LineageOS 23.2) |
| Pro mode: RAW with GCam's HDR+ and HDRNet | sunplex07's LineageOS 23.2 |
| 960 fps slow motion, 60 and 120 fps video, Sony's stabilisers | sunplex07's LineageOS 23.2, with the [Sony bridge](https://lilaccamera.github.io/bridge/install/) |

Everything Lilac does, and why: the [user guide](https://lilaccamera.github.io/). Other phones are not tested.

<details>
<summary><b>Install</b></summary>

1. **A custom ROM.** For every feature, use [sunplex07's LineageOS 23.2](https://github.com/sunplex07/lineageos-lilac-releases) and follow its own install guide. Other lilac ROMs get the first two rows of the table above.
2. **Lilac.** Install `LilacCamera.apk` from the [latest release](https://github.com/lilaccamera/lilaccamera/releases/latest) like any app. For the beta, take `LilacBeta.apk` from a [pre-release](https://github.com/lilaccamera/lilaccamera/releases); it installs beside the stable copy as **Lilac Beta**. ROMs that ship Lilac use this same APK, so their copy updates from new releases.
3. **Optional, the Sony bridge** for slow motion, 60 and 120 fps video and Sony's stabilisers: flash `LilacSonyBridge-install.zip` from the same release in LineageOS recovery. What it changes, why, and how to remove it: [Install the Sony bridge](https://lilaccamera.github.io/bridge/install/).

</details>

<details>
<summary><b>Build from source</b></summary>

You need JDK 17 and the Android SDK with platform 36, NDK 29.0.14206865 and CMake 3.22.1 (install them in the SDK Manager). Put the SDK path in `local.properties`, which Android Studio writes for you:

```properties
sdk.dir=/path/to/Android/sdk
```

Then build Lilac and the [Sony bridge](https://lilaccamera.github.io/bridge/install/) from the repository root. The Gradle wrapper downloads Gradle itself.

```bash
./gradlew assembleDefaultDebug :sonybridge:assembleDebug
```

- **Lilac:** `app/build/outputs/apk/default/debug/app-default-debug.apk`. It installs as `io.github.lilaccamera.debug`, beside a ROM's copy.
- **Bridge:** `sonybridge/build/outputs/apk/debug/sonybridge-debug.apk`. It needs a system install, normally from the recovery zip; follow the [bridge page](https://lilaccamera.github.io/bridge/install/). The bridge serves a Lilac signed with its own key or with the key of this project's releases; both debug builds use the repository's public debug key.
- **Release builds:** `assembleDefaultRelease` signs with your own key, passed as `-PRELEASE_STORE_FILE`, `-PRELEASE_STORE_PASSWORD`, `-PRELEASE_KEY_ALIAS` and `-PRELEASE_KEY_PASSWORD`. Add `-Pbeta` for the beta (`io.github.lilaccamera.beta`, named Lilac Beta). Never share a debug build: its key is public.

</details>

PhotonCamera's original README: [English](./README_EN.md), [简体中文](./README_CN.md) and [日本語](./README_JA.md). Maintainers: [CONTRIBUTING](CONTRIBUTING.md).

## License

Except for third-party components, models, fonts, LUTs, and other assets that carry their own license notices in this repository, the source code is licensed under the [Apache License 2.0](./LICENSE).

Questions and bug reports: [open an issue](https://github.com/lilaccamera/lilaccamera/issues).
