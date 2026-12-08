package com.hinnka.mycamera.processor

/** YUV adapters around the alignment, rejection and merge contracts used by MGC Spatial. */
internal object GlesYuvSpatialShaders {
    /**
     * Decode each 2x2 block once for both rejection and alignment. Clamp individual RGB samples
     * before averaging, as the Spatial guide does; alpha retains the unscaled Y average.
     */
    val prepareBlocks = """
        #version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uLuma;
        uniform sampler2D uChroma;
        uniform ivec2 uInputSize;
        uniform ivec2 uChromaSize;
        uniform int uIsP010;
        out vec4 oBlock;

        void main() {
            ivec2 block = ivec2(gl_FragCoord.xy);
            ivec2 p = block * 2;
            vec2 cbcr = texelFetch(uChroma, min(block, uChromaSize - 1), 0).rg - 0.5;
            vec3 chroma = uIsP010 != 0
                ? vec3(1.4746 * cbcr.y, -0.16455 * cbcr.x - 0.57135 * cbcr.y, 1.8814 * cbcr.x)
                : vec3(1.402 * cbcr.y, -0.344136 * cbcr.x - 0.714136 * cbcr.y, 1.772 * cbcr.x);
            vec4 sum = vec4(0.0);
            for (int y = 0; y < 2; ++y) {
                for (int x = 0; x < 2; ++x) {
                    float luma = texelFetch(
                        uLuma,
                        clamp(p + ivec2(x, y), ivec2(0), uInputSize - ivec2(1)),
                        0
                    ).r;
                    sum += vec4(clamp(vec3(luma) + chroma, 0.0, 1.0), luma);
                }
            }
            oBlock = sum * 0.25;
        }
    """.trimIndent()

    /** Share the 3x3 low-pass reads between the RGB/variance guide and Fixed14 alignment input. */
    val guideAndAlignment = """
        #version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uBlocks;
        uniform ivec2 uGuideSize;
        uniform float uExposureScale;
        uniform float uNoiseAlpha;
        uniform float uNoiseBeta;
        uniform float uGreenClippingPoint;
        uniform highp sampler2D uGrayLut;
        uniform int uUseGrayLut;
        layout(location = 0) out vec4 oGuide;
        layout(location = 1) out highp int oGray;
        layout(location = 2) out highp vec2 oLinearGray;

        float kernelWeight(int offset) {
            return offset == 0 ? 0.5 : 0.25;
        }

        void main() {
            ivec2 center = ivec2(gl_FragCoord.xy);
            vec3 weightedRgb = vec3(0.0);
            vec3 meanRgb = vec3(0.0);
            vec3 meanRgb2 = vec3(0.0);
            vec3 centerRgb = vec3(0.0);
            float weightedLuma = 0.0;
            for (int y = -1; y <= 1; ++y) {
                for (int x = -1; x <= 1; ++x) {
                    vec4 block = texelFetch(uBlocks,
                        clamp(center + ivec2(x, y), ivec2(0), uGuideSize - 1), 0);
                    vec3 rgb = block.rgb * uExposureScale;
                    float weight = kernelWeight(x) * kernelWeight(y);
                    weightedRgb += rgb * weight;
                    weightedLuma += block.a * weight;
                    if (x == 0 && y == 0) centerRgb = rgb;
                    meanRgb += rgb;
                    meanRgb2 += rgb * rgb;
                }
            }
            meanRgb /= 9.0;
            meanRgb2 /= 9.0;
            vec3 variance = max(meanRgb2 - meanRgb * meanRgb, vec3(0.0));
            // Spatial evaluates the green-noise threshold at its RGB luma coordinate.
            // Using G alone changes greenOnly selection for colored static textures.
            float averageLuma = dot(weightedRgb, vec3(0.25, 0.5, 0.25));
            float greenNoise = max(
                uNoiseAlpha * max(averageLuma, 0.0) + uNoiseBeta,
                1.0e-8
            );
            bool greenOnly = variance.g > 3.0 * greenNoise;
            vec3 referenceColor = greenOnly
                ? vec3(weightedRgb.r, centerRgb.g, weightedRgb.b)
                : weightedRgb;
            float referenceVariance = greenOnly
                ? -max(variance.g, dot(variance, vec3(1.0 / 3.0)))
                : dot(variance, vec3(1.0 / 3.0));
            if (centerRgb.g >= uGreenClippingPoint) {
                referenceColor = vec3(10000.0);
            }
            oGuide = vec4(referenceColor, referenceVariance * 1024.0);
            float gray = weightedLuma * uExposureScale;
            if (uUseGrayLut != 0) {
                // Bracket frames: map the unscaled grey level to the reference's tone (histogram match).
                int lutSize = textureSize(uGrayLut, 0).x;
                float position = clamp(weightedLuma, 0.0, 1.0) * float(lutSize) - 0.5;
                int lower = clamp(int(floor(position)), 0, lutSize - 1);
                int upper = min(lower + 1, lutSize - 1);
                gray = mix(
                    texelFetch(uGrayLut, ivec2(lower, 0), 0).r,
                    texelFetch(uGrayLut, ivec2(upper, 0), 0).r,
                    clamp(position - float(lower), 0.0, 1.0)
                );
            }
            oGray = int(floor(clamp(gray, 0.0, 1.0) * 16383.0 + 0.5));
            // Both components are exact in FP16. Filtering then recombining preserves
            // Fixed14 levels without R16F's loss of low bits on nearly flat patches.
            float coarseGray = floor(float(oGray) * (1.0 / 16.0));
            oLinearGray = vec2(coarseGray, float(oGray) - coarseGray * 16.0);
        }
    """.trimIndent()

    /** Resolve the small alignment grid at the rejection consumer, without a dense flow texture. */
    val tiledRejectionFlow = """
        uniform sampler2D uAlignment;
        uniform ivec2 uAlignmentGridSize;
        uniform int uAlignmentTileSize;
        uniform int uAlignmentGridMin;
        uniform float uAlignmentScale;
        ivec2 alignmentTile(ivec2 p) {
            p = clamp(p, ivec2(0), uGuideSize - 1);
            return clamp(p / uAlignmentTileSize - uAlignmentGridMin,
                ivec2(0), uAlignmentGridSize - 1);
        }
        vec2 alignmentAt(ivec2 tile) {
            return texelFetch(uAlignment, tile, 0).xy * uAlignmentScale;
        }
        vec4 rejectionFlow(vec2 uv) {
            ivec2 p = ivec2(uv * vec2(uGuideSize));
            ivec2 center = alignmentTile(p);
            ivec2 first = alignmentTile(p - 1);
            ivec2 last = alignmentTile(p + 1);
            vec2 flow = alignmentAt(center);
            vec2 minimumFlow = flow;
            vec2 maximumFlow = flow;
            // A 3x3 guide neighborhood intersects at most four merge tiles. Interior pixels
            // only fetch their own tile; boundary pixels visit each distinct neighbor once.
            for (int y = 0; y < 2; ++y) {
                if (first.y + y > last.y) break;
                for (int x = 0; x < 2; ++x) {
                    ivec2 tile = first + ivec2(x, y);
                    if (tile.x > last.x) break;
                    if (all(equal(tile, center))) continue;
                    vec2 value = alignmentAt(tile);
                    minimumFlow = min(minimumFlow, value);
                    maximumFlow = max(maximumFlow, value);
                }
            }
            vec2 size = vec2(uGuideSize);
            return vec4(flow / size, length((maximumFlow - minimumFlow) / size), 0.0);
        }
    """.trimIndent()

    val rejection = GlesMgcRawSpatialShaders.rejectionWithFlowSource(tiledRejectionFlow)

    /**
     * Current minus reference guide on a sparse grid, looked up as the rejection pass does: what the
     * motion check compares with its noise model. Alpha is the signal, or -1 for a sample to skip.
     */
    val rejectionNoiseProbe = """
        #version 300 es
        precision highp float;
        precision highp sampler2D;
        precision highp int;
        uniform sampler2D uBaseGuide;
        uniform sampler2D uAltGuide;
        uniform ivec2 uGuideSize;
        uniform ivec2 uProbeSize;
        out vec4 oProbe;

        $tiledRejectionFlow

        vec2 mirrorUv(vec2 uv) {
            uv = mod(uv, 2.0);
            return mix(uv, 2.0 - uv, greaterThan(uv, vec2(1.0)));
        }

        // Same filtered lookup as the rejection pass, colour only.
        vec3 sampleBiquadratic(sampler2D image, vec2 uv) {
            vec2 texelSize = 1.0 / vec2(uGuideSize);
            vec2 f = fract(uv * vec2(uGuideSize));
            vec2 c = f * f - f + 0.5;
            vec2 w0 = uv - c * texelSize;
            vec2 w1 = uv + c * texelSize;
            return 0.25 * (
                abs(texture(image, vec2(w0.x, w0.y)).rgb) +
                abs(texture(image, vec2(w0.x, w1.y)).rgb) +
                abs(texture(image, vec2(w1.x, w1.y)).rgb) +
                abs(texture(image, vec2(w1.x, w0.y)).rgb));
        }

        void main() {
            vec2 uv = gl_FragCoord.xy / vec2(uProbeSize);
            vec4 flow = rejectionFlow(uv);
            vec3 reference = sampleBiquadratic(uBaseGuide, uv);
            vec3 current = sampleBiquadratic(uAltGuide, mirrorUv(uv + flow.xy));
            // Clipped guide pixels hold 10000; where neighbouring tiles disagree by more than a
            // guide pixel, the difference is misalignment rather than noise.
            bool skip = max(reference.r, current.r) > 100.0 || flow.z * float(uGuideSize.x) > 1.0;
            oProbe = skip
                ? vec4(0.0, 0.0, 0.0, -1.0)
                : vec4(current - reference, dot(reference, vec3(1.0 / 3.0)));
        }
    """.trimIndent()

    /** Produce both quarter-resolution rejection inputs in one framebuffer pass. */
    val rejectionDownsample = """
        #version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uRejection;
        uniform sampler2D uPixelDifference;
        uniform ivec2 uInputSize;
        layout(location = 0) out float oWeight;
        layout(location = 1) out float oPixelDifference;
        float rejectionAt(vec2 p) {
            return texture(uRejection, p / vec2(uInputSize)).r;
        }
        void main() {
            vec2 source = 2.0 * floor(gl_FragCoord.xy);
            vec2 p = source + vec2(1.5);
            float rejection =
                4.0 * rejectionAt(p + vec2(-1.5, -1.5)) +
                4.0 * rejectionAt(p + vec2( 0.5, -1.5)) +
                2.0 * rejectionAt(p + vec2( 2.0, -1.5)) +
                4.0 * rejectionAt(p + vec2(-1.5,  0.5)) +
                4.0 * rejectionAt(p + vec2( 0.5,  0.5)) +
                2.0 * rejectionAt(p + vec2( 2.0,  0.5)) +
                2.0 * rejectionAt(p + vec2(-1.5,  2.0)) +
                2.0 * rejectionAt(p + vec2( 0.5,  2.0)) +
                      rejectionAt(p + vec2( 2.0,  2.0));
            oWeight = 1.0 - (rejection - 0.2) * 0.5;
            oPixelDifference = texture(uPixelDifference, (source + 1.0) / vec2(uInputSize)).r;
        }
    """.trimIndent()

    /** Pair adjacent Gaussian taps through linear filtering; the asymmetric -9..10 support stays. */
    val clippedGaussian = """
        #version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uInput;
        uniform ivec2 uSize;
        uniform vec2 uDirection;
        uniform vec2 uPairedKernel[10];
        uniform int uQuantize;
        out float oFiltered;
        void main() {
            vec2 uv = gl_FragCoord.xy / vec2(uSize);
            float filtered = 0.0;
            for (int tap = 0; tap < 10; ++tap) {
                vec2 kernel = uPairedKernel[tap];
                filtered += kernel.x * texture(uInput,
                    uv + uDirection * kernel.y / vec2(uSize)).r;
            }
            float value = min(texelFetch(uInput, ivec2(gl_FragCoord.xy), 0).r, filtered);
            oFiltered = uQuantize != 0 ? round(255.0 * clamp(value, 0.0, 1.0)) / 255.0 : value;
        }
    """.trimIndent()

    /** Spatial RBF transport adapted from Bayer phases to full-resolution YUV samples. */
    val merge = """
        #version 300 es
        precision highp float;
        precision highp int;
        uniform sampler2D uCurrentY;
        uniform sampler2D uCurrentCbCr;
        uniform sampler2D uAlignment;
        uniform sampler2D uFrameWeight;
        uniform ivec2 uImageSize;
        uniform float uExposureScale;
        uniform float uGlobalFrameWeight;
        uniform float uKernelSigma;
        uniform int uUseFrameWeight;
        out vec4 oYccAndWeight;

        int mirrorCoordinate(int coordinate, int extent) {
            if (extent <= 1) return 0;
            if (coordinate < 0) coordinate = -coordinate - 1;
            if (coordinate >= extent) coordinate = 2 * extent - coordinate - 1;
            return clamp(coordinate, 0, extent - 1);
        }

        ivec2 mirrorPixel(ivec2 p) {
            return ivec2(
                mirrorCoordinate(p.x, uImageSize.x),
                mirrorCoordinate(p.y, uImageSize.y)
            );
        }

        vec3 yccAt(ivec2 p) {
            p = mirrorPixel(p);
            float y = clamp(texelFetch(uCurrentY, p, 0).r * uExposureScale, 0.0, 1.0);
            ivec2 chromaSize = (uImageSize + ivec2(1)) / 2;
            vec2 cbcr = texelFetch(
                uCurrentCbCr,
                clamp(p / 2, ivec2(0), chromaSize - ivec2(1)),
                0
            ).rg;
            cbcr = clamp(
                vec2(0.5) + (cbcr - vec2(0.5)) * uExposureScale,
                vec2(0.0),
                vec2(1.0)
            );
            return vec3(y, cbcr);
        }

        void main() {
            ivec2 outputPixel = ivec2(gl_FragCoord.xy);
            ivec2 alignmentSize = max(textureSize(uAlignment, 0), ivec2(1));
            ivec2 tile = clamp(outputPixel / 16, ivec2(0), alignmentSize - ivec2(1));
            vec2 flow = texelFetch(uAlignment, tile, 0).xy * 2.0;
            vec2 source = vec2(outputPixel) + flow;
            ivec2 anchor = ivec2(roundEven(source));
            vec2 subpixelOffset = vec2(anchor) - source;
            vec3 value = vec3(0.0);
            float kernelWeightSum = 0.0;
            float sigmaSquared = uKernelSigma * uKernelSigma;
            for (int y = -1; y <= 1; ++y) {
                for (int x = -1; x <= 1; ++x) {
                    vec2 sampleOffset = subpixelOffset + vec2(x, y);
                    if (any(greaterThan(abs(sampleOffset), vec2(1.5)))) continue;
                    float kernelWeight = exp(
                        -0.5 * dot(sampleOffset * sampleOffset, vec2(sigmaSquared))
                    );
                    value += yccAt(anchor + ivec2(x, y)) * kernelWeight;
                    kernelWeightSum += kernelWeight;
                }
            }
            vec2 weightUv = (vec2(outputPixel) + vec2(0.5)) / vec2(uImageSize);
            float frameWeight = uUseFrameWeight != 0
                ? texture(uFrameWeight, weightUv).r
                : 1.0;
            frameWeight = clamp(frameWeight, 0.0, 1.0) * uGlobalFrameWeight;
            oYccAndWeight = vec4(value * frameWeight, kernelWeightSum * frameWeight);
        }
    """.trimIndent()

    /**
     * Brightens the camera's tone-mapped colour by uOutputGain. The lift rolls off towards white
     * (gain at black, 1 at white) and scales all channels alike, so hues and white stay put.
     * It works on the encoded values: in dark scenes the camera's output grows about in proportion
     * to the light (tested on the XZ1 Compact), so a gamma 2.2 decode lifted far too little.
     * An unset uniform reads 0 and leaves the colour unchanged.
     */
    val brightenOutput = """
        uniform float uOutputGain;

        vec3 brightenOutput(vec3 rgb) {
            if (uOutputGain <= 1.0) return rgb;
            rgb = max(rgb, vec3(0.0));
            float peak = max(max(rgb.r, rgb.g), rgb.b);
            if (peak <= 1.0e-6) return rgb;
            float lifted = uOutputGain * peak / (1.0 + (uOutputGain - 1.0) * peak);
            return rgb * (lifted / peak);
        }
    """.trimIndent()

    /**
     * Brings a bright bracket frame to the reference exposure (display gamma 2.2): it then only cleans the
     * reference's deep shadows instead of lifting them past brighter ones. A gain of 0 (unset) or 1 is a no-op.
     */
    val toReferenceExposure = """
        uniform float uSideExposureGain;

        vec3 toReferenceExposure(vec3 rgb) {
            if (uSideExposureGain <= 0.0 || uSideExposureGain >= 1.0) return rgb;
            return pow(pow(max(rgb, vec3(0.0)), vec3(2.2)) * uSideExposureGain, vec3(1.0 / 2.2));
        }
    """.trimIndent()

    /**
     * Bracket frame flow at an input pixel, interpolated between 16-pixel tile centres so the
     * resampled frame has no steps at tile edges. Flow is stored in guide (half-size) pixels.
     */
    val interpolatedFlow = """
        vec2 interpolatedFlow(highp sampler2D alignment, vec2 source) {
            ivec2 size = max(textureSize(alignment, 0), ivec2(1));
            vec2 grid = source / 16.0 - vec2(0.5);
            ivec2 t0 = ivec2(floor(grid));
            vec2 f = clamp(grid - vec2(t0), 0.0, 1.0);
            ivec2 a = clamp(t0, ivec2(0), size - ivec2(1));
            ivec2 b = clamp(t0 + ivec2(1), ivec2(0), size - ivec2(1));
            vec2 top = mix(texelFetch(alignment, a, 0).xy, texelFetch(alignment, ivec2(b.x, a.y), 0).xy, f.x);
            vec2 bottom = mix(texelFetch(alignment, ivec2(a.x, b.y), 0).xy, texelFetch(alignment, b, 0).xy, f.x);
            return mix(top, bottom, f.y) * 2.0;
        }
    """.trimIndent()

    /** Normalize native-grid samples before interpolation: merge confidence is not image alpha. */
    val lanczosOutput = buildLanczosOutput("""
        vec3 lanczosSource(ivec2 p) {
            vec4 a = texelFetch(uAccumulator, clamp(p, ivec2(0), uInputSize - 1), 0);
            return a.a > 1.0e-4 ? clamp(a.rgb / a.a, 0.0, 1.0) : vec3(0.0, 0.5, 0.5);
        }
    """.trimIndent())

    val lanczosFrameOutput = buildLanczosOutput("""
        vec3 lanczosSource(ivec2 p) {
            p = clamp(p, ivec2(0), uInputSize - 1);
            float y = texelFetch(uCurrentY, p, 0).r;
            vec2 cbcr = texelFetch(uCurrentCbCr, p / 2, 0).rg;
            return vec3(y, cbcr);
        }
    """.trimIndent())

    private fun buildLanczosOutput(source: String) = """
        #version 300 es
        precision highp float;
        precision highp int;
        precision highp sampler2D;
        uniform sampler2D uAccumulator;
        uniform sampler2D uCurrentY;
        uniform sampler2D uCurrentCbCr;
        uniform sampler2D uAlignment;
        uniform int uUseAlignment;
        uniform ivec2 uInputSize;
        uniform vec3 uTransformX;
        uniform vec3 uTransformY;
        uniform int uIsP010;
        out vec4 oColor;

        ${source.prependIndent("        ")}
        ${GlesLanczosResampling.sampleRgb.prependIndent("        ")}
        ${brightenOutput.prependIndent("        ")}
        ${toReferenceExposure.prependIndent("        ")}
        ${interpolatedFlow.prependIndent("        ")}

        void main() {
            vec2 p = gl_FragCoord.xy - vec2(0.5);
            vec2 sourcePosition = vec2(dot(vec3(p, 1.0), uTransformX),
                                       dot(vec3(p, 1.0), uTransformY));
            // Bracket frames are sampled through their flow to the reference; unset reads 0.
            if (uUseAlignment != 0) sourcePosition += interpolatedFlow(uAlignment, sourcePosition);
            vec3 ycc = sampleLanczosRgb(sourcePosition);
            float cb = ycc.y - 0.5;
            float cr = ycc.z - 0.5;
            vec3 rgb = uIsP010 != 0
                ? vec3(ycc.x + 1.4746 * cr,
                       ycc.x - 0.16455 * cb - 0.57135 * cr,
                       ycc.x + 1.8814 * cb)
                : vec3(ycc.x + 1.402 * cr,
                       ycc.x - 0.344136 * cb - 0.714136 * cr,
                       ycc.x + 1.772 * cb);
            oColor = vec4(toReferenceExposure(brightenOutput(clamp(rgb, 0.0, 1.0))), 1.0);
        }
    """.trimIndent()
}
