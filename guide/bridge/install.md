---
icon: lucide/plug
---

# Install the Sony bridge

Some of Lilac's features need a small companion app, the **Lilac Sony Bridge**, installed as a privileged system app. If your ROM ships it, you are done: this page is not for you. This page is for **testers** whose ROM has Sony's slow-motion service but not the bridge.

!!! warning "Before you start"
    - You need **LineageOS recovery** and a computer with **adb** (or the zip copied to the phone).
    - It changes the system partition. Copy off any photos you care about first: LineageOS recovery has no backup.
    - It has only been tested on **sunplex07's unofficial LineageOS 23.2 for lilac**.
    - Not for everyday users: if you just want slow motion, ask your ROM maintainer to include the bridge.

## What it does

- **Unlocks** 960 fps slow motion at 720p in Lilac's Video mode.
- **Adds** [1080p at 60 fps and 720p at 120 fps](#more-frame-rates) to Video.
- **Adds** [Sony's video stabilisation](#sony-stabilisation), Steady and Active.
- **Offers Lilac to other apps:** [see below](#photo-and-video-requests-from-other-apps).

Why a separate app: Sony's slow-motion service (cacao) only talks to privileged system apps, and its libraries can only be loaded by one. Lilac itself stays an ordinary app you can update; the bridge does the privileged part.

## What the bridge adds

These features exist **only in Lilac**, and only with the bridge. Without it, Video simply does not offer them.

### Photo and video requests from other apps

When an app asks for a photo or a video (a messenger's camera button, a contact photo, a file upload), Android lists only cameras that came with the system. The bridge is one, so it adds a **Lilac Camera** entry to that list and hands the request to Lilac. The picture goes back to the app that asked.

- The entry shows only while a Lilac signed with this project's key is installed, and only while that Lilac is **not** itself a system app. A system Lilac is listed on its own.
- After installing Lilac, **open it once**. That is when the bridge notices it.
- If the entry is missing, open Lilac once, then try again.

### More frame rates

Video can record at:

- **1080p at 60 fps**
- **720p at 120 fps**

Both are for the **rear camera at 16:9** and need good light. They show in the frame-rate step only when the bridge is installed. Details: [video](../user/video.md#frame-rates).

120 fps files play at full speed in other apps. Lilac's gallery plays them four times slower, and asks **Slowed** or **Full speed** when you share or export one.

### Sony stabilisation

The **Stabilise** item in Video steps through **Off**, **EIS+**, **Steady** and **Active**, and offers each only where it works. **Steady** and **Active** are Sony's own SteadyShot and Intelligent Active. Which size and rate allow which: [video](../user/video.md#stabilisation).

## Lilac and the bridge

- **Any newer Lilac works with your bridge:** the interface between them only grows, and Lilac uses only what the installed bridge offers. A feature that needs a newer bridge says so in the release notes.
- **Signature:** the bridge serves only a Lilac signed with the certificate of this project's releases (Lilac and, Lilac Beta), whatever key the bridge itself is signed with. A Lilac built and signed by anyone else is refused.

## Install

From the [GitHub release](https://github.com/lilaccamera/lilaccamera/releases/latest) of your Lilac, download `LilacSonyBridge-install.zip` and `LilacSonyBridge-uninstall.zip`.

1. **Boot into LineageOS recovery** and choose **Apply update** › **Apply from ADB**.
2. **Flash** the install zip from the computer:

    ```bash
    adb sideload LilacSonyBridge-install.zip
    ```

    At **Signature verification failed**, choose **Install anyway**: the zip is not signed with your ROM's key.

3. **Reboot.** In Lilac, switch to Video and swipe down on the picture: a **Slow-mo** switch appears. See [slow motion](../user/video.md#slow-motion). The new frame rates and stabilisers appear in the everyday row. If Lilac was installed after the reboot, open it once first (that is when Lilac connects to the bridge).

**What the zip changes**, all in `/system`, nothing in vendor files, SELinux settings or the bootloader:

- **Adds** the bridge: `priv-app/LilacSonyBridge`.
- **Replaces** the ROM's `app/ImageProcessorPermission` with Lilac's copy ([why](#why-the-permission-swap)). Sony's Camera keeps working.
- **Saves** the ROM's copy in `etc/lilac-backup`, for removal.
- **Adds** `addon.d/70-lilac-sonybridge.sh`, so ROM updates keep all this.

<a id="why-the-permission-swap"></a>

??? info "Why the zip swaps a permission package"
    Sony's slow-motion service only answers apps that hold one permission. From LineageOS build 20261206, a small package in the ROM grants it only to apps signed with the ROM's key, which means Sony's Camera alone, so the bridge is turned away. Lilac's copy of that package grants it to apps signed with the ROM's key **or** this project's release key: Sony's Camera and the bridge, nothing else. Only privileged system apps can reach the service anyway.

## Remove

Flash `LilacSonyBridge-uninstall.zip` the same way and reboot. It puts the ROM's own package back and deletes everything above. Lilac keeps working; the Slow-mo switch, the extra frame rates, Steady and Active, and the Lilac Camera entry for other apps disappear.

??? note "Legacy: the adb script (ROM builds before December 2026)"
    **Does not work on LineageOS builds from December 2026.**

    From build 20261206 on, the ROM lets only Sony's Camera use the slow-motion service, and the script cannot change that: use the recovery zip. The script only works on builds up to 20261116, with `LilacSonyBridge.apk` and `bridge.sh` from Lilac **0.3.0 or earlier**; newer bridges rely on the zip for that permission.

    You need **USB debugging** and **Rooted debugging** (Settings › System › Developer options; only on userdebug builds such as sunplex07's). The script writes to the system partition and **reboots the phone**. It adds one folder, `/system/priv-app/LilacSonyBridge`, and nothing else.

    1. **Check the phone** (nothing is changed): `bash bridge.sh check`. It reports `cacao: found` (Sony's slow-motion service) and `raw19 shim: found` (the RAW shim Pro mode needs).
    2. **Install**, naming the downloaded APK: `bash bridge.sh install LilacSonyBridge.apk`. The script checks the phone again, copies the APK into place and reboots.
    3. **Check again** after the reboot: the package line shows `/system/priv-app/LilacSonyBridge/` and the flags `PRIVILEGED`; the request forwarder line says `on` once Lilac is installed and opened.
    4. **Undo:** `bash bridge.sh uninstall` deletes the folder and reboots.

    If you built from source, use `sonybridge/tools/bridge.sh` and your own `sonybridge-debug.apk` with a debug-signed Lilac.

    **Without adb: a root file browser**

    If you have root on the phone but not rooted adb, you can do by hand what `bridge.sh install` does, with the same limits. This has not been tried on the phone.

    - **Prepare:** download `LilacSonyBridge.apk` as above. A copy of the bridge installed as a normal app hides the system copy, so uninstall it first if you have one (Settings › Apps).
    - **Check the ROM:** these files must exist, `/system/lib64/libcacao_client.so` and `/system/lib64/libimageprocessorjni.so` (Sony's slow-motion service) and `/vendor/lib/hw/camera.lilac-real.so` (the RAW shim, only for Pro).
    - **Unlock:** in the file browser, give it root and mount `/system` read-write (most have a switch for this).
    - **Place:** create the folder `/system/priv-app/LilacSonyBridge` and copy the APK into it under exactly the name `LilacSonyBridge.apk`.
    - **Permissions:** set the file's permissions to `rw-r--r--` (644), owned by root. The script also sets the SELinux label `u:object_r:system_file:s0`, which a file browser cannot; a file made inside that folder normally gets it anyway. If the bridge does not work after the reboot, check the label first (`ls -Z`).
    - **Reboot:** mount `/system` read-only again if the browser asks, then **reboot**. Android picks up system apps only at boot.
    - **Check:** run the checks in step 3 of the script with normal adb, or look for **Lilac Sony Bridge** in Settings › Apps with system apps shown. Then look for the Slow-mo switch as in step 3 of [Install](#install).

    **What the script's warnings mean**

    **`cacao: missing … Slow motion will not work without it.`**
    :   The ROM does not have Sony's slow-motion service or its libraries. The bridge cannot help on this ROM; the script asks `Install anyway? [y/N]` and stops unless you type `y`.

    **`raw19 shim: missing … Pro mode needs it for RAW.`**
    :   The ROM has no RAW shim. Slow motion does not need it, but Pro mode will not be available. Type `y` to install anyway.

    **`Could not check the phone; nothing was changed.`**
    :   adb could not reach the phone. Check the cable, USB debugging and Rooted debugging, then try again. The script never reports "missing" when it simply could not check.
