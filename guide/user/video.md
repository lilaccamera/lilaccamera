---
icon: lucide/video
---

# Video

## Settings

In Video the everyday row in quick settings holds **resolution**, **frame rate** (30 fps by default), **torch** and **stabilisation** (only when the camera offers more than one kind). Tap one to step to its next value.

The list below holds:

- **Aspect:** 16:9, 21:9 or Open gate (the whole sensor).
- **Log:** a flat picture to colour-grade later. The looks panel then offers a Log LUT that is either only for monitoring or baked into the video.
- **Bitrate, Mbps:** 30 (default), 60, 90, 120 or 250. Higher keeps more detail and makes bigger files.
- **Codec:** H.264 (default) plays everywhere; H.265 makes smaller files.
- **Microphone:** which microphone records the sound.

The camera key, or the volume buttons when set to Shutter, start and stop the recording too.

While recording, the top line shows the time, and the space left once under 20 minutes remain. The footer gives **Pause** and **Snapshot** (a photo from the video).

## Frame rates

The frame-rate item lists only the rates the camera really offers (30 fps by default). With the [Sony bridge](../bridge/install.md) two more appear, both for the **rear camera at 16:9** and only in good light:

- **60 fps at 1080p**
- **120 fps at 720p**

Lilac draws these frames itself, so looks, sound and Pause work as in normal video. Starting from 30 fps takes a moment longer while the camera switches mode.

A 120 fps video is an ordinary real-time file with sound: other apps play it at full speed. Lilac's [viewer](gallery.md#videos) plays the slowed part of it **four times slower, without sound**, shown as a band on the timeline whose ends you can drag, and the rest at full speed; the **¼× / 1×** choice above the timeline switches the speed. **Share** and **Export** ask **Slowed** (four times slower, no sound) or **Full speed** (the file as recorded).

## Stabilisation

The XZ1 Compact has no stabiliser in the lens, and its camera offers no electronic stabilisation of its own. Video stabilisation is the app's:

- **Enhanced (EIS+)** reads the gyroscope and corrects shake and the rolling-shutter wobble on the graphics chip, between the camera and the video encoder. It looks a few frames ahead, so the picture runs slightly behind.
- **Off** records the plain picture.

With the [Sony bridge](../bridge/install.md), two of Sony's own stabilisers join, so **Stabilise** steps through **Off**, **EIS+**, **Steady** and **Active**:

- **Steady** (SteadyShot) at 4K 30, 1080p 60, 1080p 30 and 720p 30.
- **Active** (Intelligent Active) at 1080p 30 and 720p 30. It steadies the saved clip, **not the viewfinder**, which stays as shaky as the phone.
- At 720p 120 only **Off** is offered, and EIS+ is not offered at 60 or 120 fps.

Each is offered only where it works. If you change size or rate and the current choice no longer fits, Lilac falls back to Steady, else EIS+, else Off, and says so in a short note.

Pick it under **Stabilise** in the everyday row, or set the default in Settings › Video, where **EIS+ Strength** and **EIS+ Lookahead Frames** tune it.


## Slow motion

The back sensor can record a very short burst at **960 frames a second** into its own memory. Lilac writes that burst into a normal 30 fps video, so it plays back 32 times slower.

!!! note "Only tested on sunplex07's LineageOS 23.2, with the Lilac Sony Bridge"
    Slow motion needs Sony's cacao service and the Lilac Sony Bridge on the ROM; without them the Slow-mo switch does not appear. What the ROM needs: [Get Lilac](../index.md#get-lilac). Testers whose ROM has the service but not the bridge: [install the bridge](../bridge/install.md).

<figure class="lilac-fig lilac-fig--phone" markdown="0">
<svg viewBox="0 0 340 421" role="img" aria-labelledby="sm-t sm-d" class="phone">
<title id="sm-t">A 960 fps burst during a recording</title>
<desc id="sm-d">Lilac's video screen during a slow-motion recording: the recording time at the top, the burst's frame count in the middle while the camera reads it out, the shutter as a red stop button, and the amber slow-motion burst button on the right.</desc>
<defs><linearGradient id="zw-g" x1="0" y1="0" x2="1" y2="0"><stop offset="0" stop-color="#1C1C1C" stop-opacity="0"/><stop offset=".5" stop-color="#1C1C1C"/><stop offset="1" stop-color="#1C1C1C" stop-opacity="0"/></linearGradient>
<linearGradient id="sm-g" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#6a7f9c"/><stop offset=".55" stop-color="#b59a8a"/><stop offset="1" stop-color="#4a4048"/></linearGradient>
<linearGradient id="sm-shade" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#000" stop-opacity="0"/><stop offset=".45" stop-color="#000" stop-opacity=".45"/></linearGradient>
<linearGradient id="sm-red" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#FF6668"/><stop offset="1" stop-color="#E4383C"/></linearGradient></defs>
<rect x="72.0" y="8" width="196.0" height="389.0" rx="0" class="xz-body"/>
<rect x="73.2" y="9.2" width="193.6" height="386.6" rx="0" class="xz-glass"/>
<rect x="151.9" y="27.3" width="36.2" height="2.4" rx="1.2" class="xz-slot"/>
<circle cx="117.2" cy="28.5" r="4.8" class="xz-cam"/>
<circle cx="222.8" cy="28.5" r="1.8" class="xz-slot"/>
<rect x="151.9" y="375.4" width="36.2" height="2.4" rx="1.2" class="xz-slot"/>
<rect x="83.6" y="49.0" width="172.8" height="307.2" fill="url(#sm-g)"/>
<rect x="83.6" y="270.0" width="172.8" height="86.2" fill="url(#sm-shade)"/>
<rect x="148.5" y="52.0" width="43.0" height="12.5" rx="6.2" fill="#000" fill-opacity=".5" stroke="#C9C7BF" stroke-width="0.96"/>
<circle cx="155.6" cy="58.2" r="1.9" fill="#E24B4A"/>
<text x="160.0" y="60.7" class="ui-text" style="font-family:monospace;font-weight:700">00:04</text>
<rect x="143.0" y="193.0" width="54.0" height="18.0" rx="7.7" fill="#000" fill-opacity=".55"/>
<path d="M155.3 202.0a4.3 4.3 0 1 1 -4.3 -4.3" fill="none" stroke="#fff" stroke-width="1" stroke-linecap="round"/>
<text x="160.5" y="204.6" class="ui-text" style="font-size:7.2px">96 / 177</text>
<g><rect x="131.6" y="285.3" width="76.8" height="19.2" rx="6.7" fill="#000"/><rect x="135.4" y="286.3" width="69.1" height="17.3" fill="url(#zw-g)"/><rect x="131.6" y="285.3" width="76.8" height="19.2" rx="6.7" fill="none" stroke="#4A4A4A" stroke-width="0.72"/><path d="M136.7 287.7V290.1" stroke="#000" stroke-opacity="0.16" stroke-width="0.77"/><path d="M136.0 287.7V290.1" stroke="rgb(36,36,36)" stroke-opacity="0.06" stroke-width="0.72"/><path d="M136.7 299.7V302.1" stroke="#000" stroke-opacity="0.16" stroke-width="0.77"/><path d="M136.0 299.7V302.1" stroke="rgb(36,36,36)" stroke-opacity="0.06" stroke-width="0.72"/><path d="M138.3 287.7V302.1" stroke="#000" stroke-opacity="0.31" stroke-width="0.77"/><path d="M137.5 287.7V302.1" stroke="rgb(44,44,44)" stroke-opacity="0.18" stroke-width="0.72"/><path d="M140.8 287.7V302.1" stroke="#000" stroke-opacity="0.45" stroke-width="0.77"/><path d="M140.1 287.7V302.1" stroke="rgb(55,55,55)" stroke-opacity="0.33" stroke-width="0.72"/><path d="M144.3 287.7V302.1" stroke="#000" stroke-opacity="0.58" stroke-width="0.77"/><path d="M143.5 287.7V302.1" stroke="rgb(69,69,69)" stroke-opacity="0.49" stroke-width="0.72"/><path d="M148.6 287.7V290.1" stroke="#000" stroke-opacity="0.69" stroke-width="0.77"/><path d="M147.8 287.7V290.1" stroke="rgb(84,84,84)" stroke-opacity="0.65" stroke-width="0.72"/><path d="M148.6 299.7V302.1" stroke="#000" stroke-opacity="0.69" stroke-width="0.77"/><path d="M147.8 299.7V302.1" stroke="rgb(84,84,84)" stroke-opacity="0.65" stroke-width="0.72"/><path d="M153.5 287.7V302.1" stroke="#000" stroke-opacity="0.78" stroke-width="0.77"/><path d="M152.7 287.7V302.1" stroke="rgb(98,98,98)" stroke-opacity="0.79" stroke-width="0.72"/><path d="M158.9 287.7V302.1" stroke="#000" stroke-opacity="0.85" stroke-width="0.77"/><path d="M158.2 287.7V302.1" stroke="rgb(109,109,109)" stroke-opacity="0.91" stroke-width="0.72"/><path d="M164.8 287.7V302.1" stroke="#000" stroke-opacity="0.89" stroke-width="0.77"/><path d="M164.0 287.7V302.1" stroke="rgb(117,117,117)" stroke-opacity="0.98" stroke-width="0.72"/><path d="M170.8 287.7V290.1" stroke="#000" stroke-opacity="0.90" stroke-width="0.77"/><path d="M170.0 287.7V290.1" stroke="rgb(120,120,120)" stroke-opacity="1.00" stroke-width="0.72"/><path d="M170.8 299.7V302.1" stroke="#000" stroke-opacity="0.90" stroke-width="0.77"/><path d="M170.0 299.7V302.1" stroke="rgb(120,120,120)" stroke-opacity="1.00" stroke-width="0.72"/><path d="M176.8 287.7V302.1" stroke="#000" stroke-opacity="0.89" stroke-width="0.77"/><path d="M176.0 287.7V302.1" stroke="rgb(117,117,117)" stroke-opacity="0.98" stroke-width="0.72"/><path d="M182.6 287.7V302.1" stroke="#000" stroke-opacity="0.85" stroke-width="0.77"/><path d="M181.8 287.7V302.1" stroke="rgb(109,109,109)" stroke-opacity="0.91" stroke-width="0.72"/><path d="M188.1 287.7V302.1" stroke="#000" stroke-opacity="0.78" stroke-width="0.77"/><path d="M187.3 287.7V302.1" stroke="rgb(98,98,98)" stroke-opacity="0.79" stroke-width="0.72"/><path d="M193.0 287.7V290.1" stroke="#000" stroke-opacity="0.69" stroke-width="0.77"/><path d="M192.2 287.7V290.1" stroke="rgb(84,84,84)" stroke-opacity="0.65" stroke-width="0.72"/><path d="M193.0 299.7V302.1" stroke="#000" stroke-opacity="0.69" stroke-width="0.77"/><path d="M192.2 299.7V302.1" stroke="rgb(84,84,84)" stroke-opacity="0.65" stroke-width="0.72"/><path d="M197.2 287.7V302.1" stroke="#000" stroke-opacity="0.58" stroke-width="0.77"/><path d="M196.5 287.7V302.1" stroke="rgb(69,69,69)" stroke-opacity="0.49" stroke-width="0.72"/><path d="M200.7 287.7V302.1" stroke="#000" stroke-opacity="0.45" stroke-width="0.77"/><path d="M199.9 287.7V302.1" stroke="rgb(55,55,55)" stroke-opacity="0.33" stroke-width="0.72"/><path d="M203.2 287.7V302.1" stroke="#000" stroke-opacity="0.31" stroke-width="0.77"/><path d="M202.5 287.7V302.1" stroke="rgb(44,44,44)" stroke-opacity="0.18" stroke-width="0.72"/><path d="M204.8 287.7V290.1" stroke="#000" stroke-opacity="0.16" stroke-width="0.77"/><path d="M204.0 287.7V290.1" stroke="rgb(36,36,36)" stroke-opacity="0.06" stroke-width="0.72"/><path d="M204.8 299.7V302.1" stroke="#000" stroke-opacity="0.16" stroke-width="0.77"/><path d="M204.0 299.7V302.1" stroke="rgb(36,36,36)" stroke-opacity="0.06" stroke-width="0.72"/><text transform="translate(170.0 294.9) scale(1.00 1)" y="2.7" text-anchor="middle" font-family="Roboto Condensed,Arial Narrow,sans-serif" font-stretch="condensed" font-size="7.7" font-weight="700" fill="#fff" fill-opacity="1.00">1</text><text transform="translate(192.2 294.9) scale(0.77 1)" y="2.7" text-anchor="middle" font-family="Roboto Condensed,Arial Narrow,sans-serif" font-stretch="condensed" font-size="7.7" font-weight="700" fill="#9C9A92" fill-opacity="0.67">2</text><path d="M167.1 308.3H172.9L170.0 305.0Z" fill="#FF9C00"/></g>
<circle cx="170.0" cy="329.4" r="18.7" fill="none" stroke="#FF0000" stroke-opacity=".85" stroke-width="0.96"/>
<rect x="161.35" y="320.75" width="17.3" height="17.3" rx="3.8" fill="url(#sm-red)"/>
<rect x="226.2" y="318.4" width="22.0" height="22.0" rx="5.8" fill="none" stroke="#C9C7BF" stroke-width="0.96"/>
<image href="../icons/BoltLine.svg" x="231.0" y="323.1" width="12.5" height="12.5" class="ui-icon ui-amber" opacity="1.0"/>
</svg>
<figcaption>A 960 fps burst during a recording, to scale.</figcaption>
</figure>

**How to use it**

1. In Video, swipe down on the picture and turn **Slow-mo** on. It switches to 720p; the top edge shows **Super slow-mo 960**.
2. Press the shutter to start recording. Starting takes a few seconds while the camera switches to Sony's mode.
3. At the moment that matters, press the camera key, or the amber ![Slow-mo burst](../icons/BoltLine.svg){ .icon } button in the footer. A counter shows the frames, then a tick.
4. Press the shutter to stop.

**Limits**

- **720p only.** Choosing another resolution turns slow motion off.
- **One burst per recording.** The burst button greys out after it fires; start a new recording for another.
- **The burst is short:** 177 frames, under a fifth of a second of real time, which plays as about 6 seconds.
- **It needs bright light:** each frame is at most 1/960 s. "Too dark for slow-mo" warns when it would need more than about ISO 1600. Under mains lighting, expect flicker.
- **Back camera only.** Torch and stabilisation are off while it is on.
- The rest of the recording is normal 30 fps video with sound; the slow part is silent.
- The heat limits below apply; several recordings in a row heat the sensor quickly.

## Overheating

Long recordings heat the phone. Lilac watches its temperatures once a second while recording and stops before the phone gets too hot.

| Reading | Warns at | Stops at |
|---|---|---|
| Camera sensor | 59 °C | 65 °C |
| Phone body | 47 °C | 52 °C |
| Battery | 47 °C | 50 °C |

- **Warning:** from a warning point, a gauge appears under the recording time with the temperature and the stop point. It turns red two thirds of the way there.
- **Stop:** the video is saved first, then the camera turns off and a card shows what stopped it and how far the phone still has to cool. At 42 °C on the phone body it says "Cool enough to record"; tap **Back to camera**.
- **Too hot to start:** if a reading is already at its stop point, recording does not start.

The phone body reads much cooler than the camera sensor. They are different sensors: the camera's image sensor runs about 13 °C warmer than the board. Cooling to 42 °C on the board lets the sensor start again near 55 °C, with room for another clip.

Heat is only checked while recording video; photo modes are not affected.
