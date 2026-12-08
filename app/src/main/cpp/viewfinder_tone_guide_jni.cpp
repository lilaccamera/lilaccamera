// ViewfinderToneGuide's numeric work: picks the viewfinder orientation that matches the render,
// derives a cell grid of brightness gains from both frames, and scales the render by it in place,
// never brightening where the blurred viewfinder luma nears its clip.
#include <algorithm>
#include <android/bitmap.h>
#include <cmath>
#include <cstdint>
#include <jni.h>
#include <vector>

namespace {

constexpr int kSampleStep = 4;
constexpr float kMinCorrelation = .8f;
constexpr float kMinGain = 1.f / 16.f;
constexpr float kMaxGain = 2.f;
constexpr float kClipLuma = .95f;
// [1 2 1] passes over the 24-column gain grid that make its broad part: about two cells of spread.
constexpr int kBroadPasses = 8;
// Darkest share of pixels matched to the viewfinder, the code the matching toe ends at, and its most depth.
constexpr float kBlackPercentile = .01f;
constexpr float kToeKnee = .25f;
constexpr float kMaxBlack = .08f;

/** The [q] quantile of [values], which it reorders. */
float Percentile(std::vector<float>& values, float q) {
  if (values.empty()) return 0.f;
  const auto nth = values.begin() + static_cast<std::ptrdiff_t>(q * static_cast<float>(values.size() - 1));
  std::nth_element(values.begin(), nth, values.end());
  return *nth;
}

float Smooth(float t) { return t * t * (3.f - 2.f * t); }
float Luma(float r, float g, float b) { return .299f * r + .587f * g + .114f * b; }
float Lin(float v) { return std::pow(std::max(v, 0.f), 2.2f); }

/** Display-encoded luma of every [step]-th pixel of a locked RGBA_F16 or RGBA_8888 bitmap. */
std::vector<float> SampleLuma(const AndroidBitmapInfo& info, const uint8_t* pixels, int step, bool linear,
                              int* sw, int* sh) {
  const int w = static_cast<int>(info.width);
  const int h = static_cast<int>(info.height);
  *sw = (w + step - 1) / step;
  *sh = (h + step - 1) / step;
  std::vector<float> out(static_cast<size_t>(*sw) * *sh);
  for (int sy = 0; sy < *sh; ++sy) {
    const uint8_t* row = pixels + static_cast<size_t>(sy) * step * info.stride;
    for (int sx = 0; sx < *sw; ++sx) {
      float c[3];
      if (info.format == ANDROID_BITMAP_FORMAT_RGBA_F16) {
        const auto* p = reinterpret_cast<const __fp16*>(row) + static_cast<size_t>(sx) * step * 4;
        for (int i = 0; i < 3; ++i) {
          const float v = std::clamp(static_cast<float>(p[i]), 0.f, 1.f);
          c[i] = linear ? std::pow(v, 1.f / 2.2f) : v;
        }
      } else {
        const uint8_t* p = row + static_cast<size_t>(sx) * step * 4;
        for (int i = 0; i < 3; ++i) c[i] = p[i] / 255.f;
      }
      out[static_cast<size_t>(sy) * *sw + sx] = Luma(c[0], c[1], c[2]);
    }
  }
  return out;
}

/** Mean of [values] (a [vw] x [vh] image) per cell of a [gx] x [gy] grid, weighted by [weights]. */
std::vector<float> GridMean(const std::vector<float>& values, int vw, int vh, int gx, int gy,
                            const std::vector<float>* weights) {
  std::vector<double> sum(gx * gy);
  std::vector<int> count(gx * gy);
  for (int y = 0; y < vh; ++y) {
    const int cy = std::min(y * gy / vh, gy - 1);
    for (int x = 0; x < vw; ++x) {
      const size_t i = static_cast<size_t>(y) * vw + x;
      const int cell = cy * gx + std::min(x * gx / vw, gx - 1);
      sum[cell] += values[i] * (weights ? (*weights)[i] : 1.f);
      count[cell]++;
    }
  }
  // Weighted cells still divide by the cell size: the caller divides by the weights' own mean.
  std::vector<float> out(gx * gy);
  for (int i = 0; i < gx * gy; ++i) out[i] = static_cast<float>(sum[i] / std::max(count[i], 1));
  return out;
}

/** [passes] separable [1 2 1] / 4 passes with edge clamping, in place. */
std::vector<float>& Blur(std::vector<float>& a, int w, int h, int passes) {
  std::vector<float> tmp(a.size());
  for (int n = 0; n < passes; ++n) {
    for (int y = 0; y < h; ++y) {
      const float* r = &a[static_cast<size_t>(y) * w];
      for (int x = 0; x < w; ++x) {
        tmp[static_cast<size_t>(y) * w + x] = .25f * r[std::max(x - 1, 0)] + .5f * r[x] + .25f * r[std::min(x + 1, w - 1)];
      }
    }
    for (int y = 0; y < h; ++y) {
      const float* u = &tmp[static_cast<size_t>(std::max(y - 1, 0)) * w];
      const float* m = &tmp[static_cast<size_t>(y) * w];
      const float* d = &tmp[static_cast<size_t>(std::min(y + 1, h - 1)) * w];
      for (int x = 0; x < w; ++x) a[static_cast<size_t>(y) * w + x] = .25f * u[x] + .5f * m[x] + .25f * d[x];
    }
  }
  return a;
}

double Correlation(const std::vector<float>& a, const std::vector<float>& b) {
  double ma = 0, mb = 0;
  for (size_t i = 0; i < a.size(); ++i) {
    ma += a[i];
    mb += b[i];
  }
  ma /= a.size();
  mb /= b.size();
  double ab = 0, aa = 0, bb = 0;
  for (size_t i = 0; i < a.size(); ++i) {
    const double da = a[i] - ma, db = b[i] - mb;
    ab += da * db;
    aa += da * da;
    bb += db * db;
  }
  return aa > 0 && bb > 0 ? ab / std::sqrt(aa * bb) : -1.0;
}

template <typename Pixel, typename Scale>
void ScaleRows(uint8_t* pixels, const AndroidBitmapInfo& info, const std::vector<float>& cells, int gx, int gy,
               const std::vector<float>& vf, int vw, int vh, Scale scale) {
  const int w = static_cast<int>(info.width);
  const int h = static_cast<int>(info.height);
  std::vector<int> cell_x0(w), vf_x(w);
  std::vector<float> cell_fx(w);
  for (int x = 0; x < w; ++x) {
    const float cx = std::clamp((x + .5f) / w * gx - .5f, 0.f, static_cast<float>(gx - 1));
    cell_x0[x] = static_cast<int>(cx);
    cell_fx[x] = cx - cell_x0[x];
    vf_x[x] = std::min(static_cast<int>(static_cast<int64_t>(x) * vw / w), vw - 1);
  }
  for (int y = 0; y < h; ++y) {
    const float cy = std::clamp((y + .5f) / h * gy - .5f, 0.f, static_cast<float>(gy - 1));
    const int y0 = static_cast<int>(cy);
    const int y1 = std::min(y0 + 1, gy - 1);
    const float fy = cy - y0;
    const float* vf_row = &vf[static_cast<size_t>(std::min(static_cast<int>(static_cast<int64_t>(y) * vh / h), vh - 1)) * vw];
    auto* row = reinterpret_cast<Pixel*>(pixels + static_cast<size_t>(y) * info.stride);
    for (int x = 0; x < w; ++x) {
      const int x0 = cell_x0[x];
      const int x1 = std::min(x0 + 1, gx - 1);
      const float fx = cell_fx[x];
      float k = (cells[y0 * gx + x0] * (1 - fx) + cells[y0 * gx + x1] * fx) * (1 - fy) +
                (cells[y1 * gx + x0] * (1 - fx) + cells[y1 * gx + x1] * fx) * fy;
      if (k > 1.f) k += (1.f - k) * Smooth(std::clamp((vf_row[vf_x[x]] - .90f) / .08f, 0.f, 1.f));
      if (k != 1.f) scale(row + x * 4, k);
    }
  }
}

/** Luma of a viewfinder candidate (RGBA_8888), or empty when it cannot be read. */
std::vector<float> ViewfinderLuma(JNIEnv* env, jobject bitmap, int* vw, int* vh) {
  AndroidBitmapInfo info;
  void* pixels = nullptr;
  if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
      info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
    return {};
  }
  auto out = SampleLuma(info, static_cast<uint8_t*>(pixels), 1, false, vw, vh);
  AndroidBitmap_unlockPixels(env, bitmap);
  return out;
}

}  // namespace

/**
 * Returns {applied, candidate index, correlation, gain min, gain max}, or null when the render
 * cannot be locked. [linear]: the render's half floats hold linear light, not display codes. [strength]: the
 * fraction of the way (in log brightness) the render moves toward the viewfinder; gain min/max are reported in full.
 */
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_hinnka_mycamera_raw_ViewfinderToneGuide_guideNative(
    JNIEnv* env, jobject /* thiz */, jobject render, jobjectArray candidates, jint gx, jboolean linear,
    jfloat strength) {
  AndroidBitmapInfo info;
  if (AndroidBitmap_getInfo(env, render, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return nullptr;
  if (info.format != ANDROID_BITMAP_FORMAT_RGBA_F16 && info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return nullptr;
  const int w = static_cast<int>(info.width);
  const int h = static_cast<int>(info.height);
  const int gy = std::max(1, (gx * h + w / 2) / w);
  void* locked = nullptr;
  if (AndroidBitmap_lockPixels(env, render, &locked) != ANDROID_BITMAP_RESULT_SUCCESS) return nullptr;
  auto* pixels = static_cast<uint8_t*>(locked);
  float result[6] = {0, -1, -1, 1, 1, 0};

  int sw = 0, sh = 0;
  const auto render_samples = SampleLuma(info, pixels, kSampleStep, linear, &sw, &sh);
  const auto render_grid = GridMean(render_samples, sw, sh, gx, gy, nullptr);

  // The viewfinder in the render's orientation: the candidate whose layout matches best.
  std::vector<float> vf;
  int vw = 0, vh = 0;
  double best = -1;
  for (jsize c = 0; c < env->GetArrayLength(candidates); ++c) {
    jobject bitmap = env->GetObjectArrayElement(candidates, c);
    int cw = 0, ch = 0;
    auto luma = ViewfinderLuma(env, bitmap, &cw, &ch);
    env->DeleteLocalRef(bitmap);
    if (luma.empty()) continue;
    const double corr = Correlation(render_grid, GridMean(luma, cw, ch, gx, gy, nullptr));
    if (corr > best) {
      best = corr;
      vf = std::move(luma);
      vw = cw;
      vh = ch;
      result[1] = static_cast<float>(c);
    }
  }
  result[2] = static_cast<float>(best);

  if (!vf.empty() && best >= kMinCorrelation) {
    // Linear cell means over pixels the viewfinder did not clip, for both frames.
    std::vector<float> vf_unclipped(vf.size()), linear_vf(vf.size());
    for (size_t i = 0; i < vf.size(); ++i) {
      vf_unclipped[i] = vf[i] < kClipLuma ? 1.f : 0.f;
      linear_vf[i] = Lin(vf[i]);
    }
    std::vector<float> mask_at_sample(render_samples.size()), linear_render(render_samples.size());
    for (int sy = 0; sy < sh; ++sy) {
      const int vy = std::min(static_cast<int>(static_cast<int64_t>(sy) * kSampleStep * vh / h), vh - 1);
      for (int sx = 0; sx < sw; ++sx) {
        const int vx = std::min(static_cast<int>(static_cast<int64_t>(sx) * kSampleStep * vw / w), vw - 1);
        const size_t i = static_cast<size_t>(sy) * sw + sx;
        mask_at_sample[i] = vf_unclipped[static_cast<size_t>(vy) * vw + vx];
        linear_render[i] = Lin(render_samples[i]);
      }
    }
    const auto cell_mask = GridMean(mask_at_sample, sw, sh, gx, gy, nullptr);
    auto vf_mean = GridMean(linear_vf, vw, vh, gx, gy, &vf_unclipped);
    auto render_mean = GridMean(linear_render, sw, sh, gx, gy, &mask_at_sample);
    auto vf_mask_blur = GridMean(vf_unclipped, vw, vh, gx, gy, nullptr);
    auto render_mask_blur = cell_mask;
    Blur(vf_mean, gx, gy, 2);
    Blur(render_mean, gx, gy, 2);
    Blur(vf_mask_blur, gx, gy, 2);
    Blur(render_mask_blur, gx, gy, 2);
    // An encoded render is close to a 2.2 power: scaling linear light by g scales the code by g^(1/2.2).
    const float power = linear ? 1.f : 1.f / 2.2f;
    std::vector<float> log_gain(gx * gy);
    float lo = kMaxGain, hi = kMinGain;
    for (int i = 0; i < gx * gy; ++i) {
      const float target = vf_mean[i] / std::max(vf_mask_blur[i], 1e-3f);
      const float current = render_mean[i] / std::max(render_mask_blur[i], 1e-3f);
      float g = std::clamp(target / std::max(current, 1e-5f), kMinGain, kMaxGain);
      // Mostly clipped cells keep the render.
      g = 1.f + (g - 1.f) * std::clamp(cell_mask[i] * 2.f, 0.f, 1.f);
      lo = std::min(lo, g);
      hi = std::max(hi, g);
      log_gain[i] = std::log(g);
    }
    // The broad part of the gain (vignetting, overall level) always applies; [strength] scales only the local
    // part, which is where the render's own shadow lift and highlight compression live.
    auto broad = log_gain;
    Blur(broad, gx, gy, kBroadPasses);
    std::vector<float> cell_factor(gx * gy), code_factor(gx * gy);
    for (int i = 0; i < gx * gy; ++i) {
      const float log_cell = broad[i] + strength * (log_gain[i] - broad[i]);
      cell_factor[i] = std::exp(power * log_cell);
      code_factor[i] = std::exp(log_cell / 2.2f);
    }
    // A lifted render floor reads as a grey veil: a toe below kToeKnee moves the guided render's darkest percent
    // to where the viewfinder's is, leaving mid-tones, highlights and the shadow lift above the knee alone.
    std::vector<float> guided(render_samples.size());
    for (int sy = 0; sy < sh; ++sy) {
      const int cy = std::min(sy * gy / sh, gy - 1);
      for (int sx = 0; sx < sw; ++sx) {
        const size_t i = static_cast<size_t>(sy) * sw + sx;
        guided[i] = render_samples[i] * code_factor[cy * gx + std::min(sx * gx / sw, gx - 1)];
      }
    }
    std::vector<float> vf_sorted = vf;
    const float render_black = Percentile(guided, kBlackPercentile);
    const float above = std::max(1.f - render_black / kToeKnee, 0.f);
    const float black = above > 0.f
        ? std::clamp((render_black - Percentile(vf_sorted, kBlackPercentile)) / (above * above), 0.f, kMaxBlack)
        : 0.f;
    result[5] = black;
    const auto toe = [black](float code) {
      const float t = std::max(1.f - code / kToeKnee, 0.f);
      return std::max(code - black * t * t, 0.f);
    };
    // Where the viewfinder nears its clip, never brighten.
    Blur(vf, vw, vh, 3);
    if (info.format == ANDROID_BITMAP_FORMAT_RGBA_F16 && linear) {
      ScaleRows<__fp16>(pixels, info, cell_factor, gx, gy, vf, vw, vh, [=](__fp16* p, float k) {
        for (int c = 0; c < 3; ++c) {
          const float code = std::pow(std::max(static_cast<float>(p[c]) * k, 0.f), 1.f / 2.2f);
          p[c] = static_cast<__fp16>(std::pow(toe(code), 2.2f));
        }
      });
    } else if (info.format == ANDROID_BITMAP_FORMAT_RGBA_F16) {
      ScaleRows<__fp16>(pixels, info, cell_factor, gx, gy, vf, vw, vh, [=](__fp16* p, float k) {
        for (int c = 0; c < 3; ++c) {
          p[c] = static_cast<__fp16>(toe(static_cast<float>(p[c]) * k));
        }
      });
    } else {
      ScaleRows<uint8_t>(pixels, info, cell_factor, gx, gy, vf, vw, vh, [=](uint8_t* p, float k) {
        for (int c = 0; c < 3; ++c) {
          p[c] = static_cast<uint8_t>(std::min(toe(p[c] * k / 255.f) * 255.f + .5f, 255.f));
        }
      });
    }
    result[0] = 1;
    result[3] = lo;
    result[4] = hi;
  }
  AndroidBitmap_unlockPixels(env, render);
  jfloatArray out = env->NewFloatArray(6);
  if (out) env->SetFloatArrayRegion(out, 0, 6, result);
  return out;
}
