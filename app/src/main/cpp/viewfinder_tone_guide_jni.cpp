// ViewfinderToneGuide's numeric work: picks the viewfinder orientation that matches the render,
// derives a cell grid of brightness gains from both frames, and scales the render by it in place,
// never brightening where the blurred viewfinder luma nears its clip; then gives the render the viewfinder's
// saturation and a local-contrast boost.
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
// Finishing: texture below about kBaseRadius quarter-resolution pixels (edge-aware, so bright edges do not halo) is
// boosted by kDetailAmount in log brightness, and saturation is raised up to kMaxSaturation to match the viewfinder.
constexpr int kBaseRadius = 6;
constexpr float kBaseEdge = .04f;
constexpr float kDetailAmount = .8f;
constexpr float kMaxSaturation = 2.f;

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

/** Box mean of radius [r] over a [w] x [h] image, edges clamped. */
std::vector<float> BoxMean(const std::vector<float>& a, int w, int h, int r) {
  std::vector<float> tmp(a.size()), out(a.size());
  const float n = 2.f * r + 1.f;
  for (int y = 0; y < h; ++y) {
    const float* row = &a[static_cast<size_t>(y) * w];
    float sum = 0;
    for (int x = -r - 1; x < r; ++x) sum += row[std::clamp(x, 0, w - 1)];
    for (int x = 0; x < w; ++x) {
      sum += row[std::min(x + r, w - 1)] - row[std::max(x - r - 1, 0)];
      tmp[static_cast<size_t>(y) * w + x] = sum / n;
    }
  }
  for (int x = 0; x < w; ++x) {
    float sum = 0;
    for (int y = -r - 1; y < r; ++y) sum += tmp[static_cast<size_t>(std::clamp(y, 0, h - 1)) * w + x];
    for (int y = 0; y < h; ++y) {
      sum += tmp[static_cast<size_t>(std::min(y + r, h - 1)) * w + x] - tmp[static_cast<size_t>(std::max(y - r - 1, 0)) * w + x];
      out[static_cast<size_t>(y) * w + x] = sum / n;
    }
  }
  return out;
}

/** Mean of chroma (max - min) over luma for mid-tone pixels: a saturation measure in display codes. */
struct SaturationSum {
  double sum = 0;
  int count = 0;
  void Add(float r, float g, float b) {
    const float l = Luma(r, g, b);
    if (l <= .06f || l >= .9f) return;
    sum += (std::max({r, g, b}) - std::min({r, g, b})) / l;
    count++;
  }
  float Mean() const { return count > 0 ? static_cast<float>(sum / count) : 0.f; }
};

/** Saturation of a viewfinder candidate (RGBA_8888), 0 when it cannot be read. */
float ViewfinderSaturation(JNIEnv* env, jobject bitmap) {
  AndroidBitmapInfo info;
  void* pixels = nullptr;
  if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
      info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
    return 0.f;
  }
  SaturationSum s;
  for (uint32_t y = 0; y < info.height; ++y) {
    const uint8_t* row = static_cast<uint8_t*>(pixels) + static_cast<size_t>(y) * info.stride;
    for (uint32_t x = 0; x < info.width; ++x) s.Add(row[x * 4] / 255.f, row[x * 4 + 1] / 255.f, row[x * 4 + 2] / 255.f);
  }
  AndroidBitmap_unlockPixels(env, bitmap);
  return s.Mean();
}

/** A render pixel's colour in display codes, and back; [linear] half floats hold linear light. */
template <typename Pixel>
void ReadCodes(const Pixel* p, bool linear, float* c) {
  for (int i = 0; i < 3; ++i) {
    if constexpr (sizeof(Pixel) == 1) {
      c[i] = p[i] / 255.f;
    } else {
      const float v = static_cast<float>(p[i]);
      c[i] = linear ? std::pow(std::max(v, 0.f), 1.f / 2.2f) : v;
    }
  }
}

template <typename Pixel>
void WriteCodes(Pixel* p, bool linear, const float* c) {
  for (int i = 0; i < 3; ++i) {
    if constexpr (sizeof(Pixel) == 1) {
      p[i] = static_cast<uint8_t>(std::clamp(c[i] * 255.f + .5f, 0.f, 255.f));
    } else {
      const float v = std::max(c[i], 0.f);
      p[i] = static_cast<__fp16>(linear ? std::pow(v, 2.2f) : v);
    }
  }
}

/**
 * Boosts texture against an edge-aware quarter-resolution base and raises saturation toward [target_saturation]
 * (a SaturationSum mean; 0 leaves it). Returns the saturation factor used.
 */
template <typename Pixel>
float Finish(uint8_t* pixels, const AndroidBitmapInfo& info, bool linear, float target_saturation) {
  const int w = static_cast<int>(info.width);
  const int h = static_cast<int>(info.height);
  const int qw = std::max(w / 4, 1), qh = std::max(h / 4, 1);
  std::vector<float> q(static_cast<size_t>(qw) * qh);
  SaturationSum render_sat;
  for (int qy = 0; qy < qh; ++qy) {
    for (int qx = 0; qx < qw; ++qx) {
      float sum[3] = {0, 0, 0};
      int n = 0;
      for (int y = qy * 4; y < std::min(qy * 4 + 4, h); ++y) {
        const auto* row = reinterpret_cast<const Pixel*>(pixels + static_cast<size_t>(y) * info.stride);
        for (int x = qx * 4; x < std::min(qx * 4 + 4, w); ++x) {
          float c[3];
          ReadCodes(row + x * 4, linear, c);
          for (int i = 0; i < 3; ++i) sum[i] += c[i];
          n++;
        }
      }
      for (float& v : sum) v /= std::max(n, 1);
      render_sat.Add(sum[0], sum[1], sum[2]);
      q[static_cast<size_t>(qy) * qw + qx] = std::log(std::max(Luma(sum[0], sum[1], sum[2]), 1.f / 255.f));
    }
  }
  // Guided filter of the log luma by itself: smooth inside regions, steps kept at strong edges.
  std::vector<float> qq(q.size());
  for (size_t i = 0; i < q.size(); ++i) qq[i] = q[i] * q[i];
  const auto mean = BoxMean(q, qw, qh, kBaseRadius);
  const auto mean_sq = BoxMean(qq, qw, qh, kBaseRadius);
  std::vector<float> a(q.size()), b(q.size());
  for (size_t i = 0; i < q.size(); ++i) {
    const float var = std::max(mean_sq[i] - mean[i] * mean[i], 0.f);
    a[i] = var / (var + kBaseEdge);
    b[i] = mean[i] - a[i] * mean[i];
  }
  const auto ma = BoxMean(a, qw, qh, kBaseRadius);
  const auto mb = BoxMean(b, qw, qh, kBaseRadius);
  std::vector<float> base(q.size());
  for (size_t i = 0; i < q.size(); ++i) base[i] = ma[i] * q[i] + mb[i];

  const float measured = render_sat.Mean();
  const float saturation = measured > 0.f && target_saturation > 0.f
      ? std::clamp(target_saturation / measured, 1.f, kMaxSaturation) : 1.f;
  std::vector<int> bx0(w);
  std::vector<float> bfx(w);
  for (int x = 0; x < w; ++x) {
    const float fx = std::clamp((x + .5f) / 4.f - .5f, 0.f, static_cast<float>(qw - 1));
    bx0[x] = static_cast<int>(fx);
    bfx[x] = fx - bx0[x];
  }
  for (int y = 0; y < h; ++y) {
    const float fy = std::clamp((y + .5f) / 4.f - .5f, 0.f, static_cast<float>(qh - 1));
    const int y0 = static_cast<int>(fy);
    const int y1 = std::min(y0 + 1, qh - 1);
    const float ty = fy - y0;
    const float* r0 = &base[static_cast<size_t>(y0) * qw];
    const float* r1 = &base[static_cast<size_t>(y1) * qw];
    auto* row = reinterpret_cast<Pixel*>(pixels + static_cast<size_t>(y) * info.stride);
    for (int x = 0; x < w; ++x) {
      const int x0 = bx0[x];
      const int x1 = std::min(x0 + 1, qw - 1);
      const float tx = bfx[x];
      const float base_log = (r0[x0] * (1 - tx) + r0[x1] * tx) * (1 - ty) + (r1[x0] * (1 - tx) + r1[x1] * tx) * ty;
      float c[3];
      ReadCodes(row + x * 4, linear, c);
      const float l = std::max(Luma(c[0], c[1], c[2]), 1.f / 255.f);
      // No boost near black (noise) or near white (would clip).
      const float weight = std::clamp((l - .02f) / .06f, 0.f, 1.f) * std::clamp((.97f - l) / .1f, 0.f, 1.f);
      const float k = weight > 0.f ? std::exp(weight * kDetailAmount * (std::log(l) - base_log)) : 1.f;
      const float lk = l * k;
      for (float& v : c) v = lk + saturation * (v * k - lk);
      WriteCodes(row + x * 4, linear, c);
    }
  }
  return saturation;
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
 * Returns {applied, candidate index, correlation, gain min, gain max, black, saturation}, or null when the render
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
  float result[7] = {0, -1, -1, 1, 1, 0, 1};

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
    jobject chosen = env->GetObjectArrayElement(candidates, static_cast<jsize>(result[1]));
    const float vf_saturation = ViewfinderSaturation(env, chosen);
    env->DeleteLocalRef(chosen);
    result[6] = info.format == ANDROID_BITMAP_FORMAT_RGBA_F16
        ? Finish<__fp16>(pixels, info, linear, vf_saturation)
        : Finish<uint8_t>(pixels, info, linear, vf_saturation);
    result[0] = 1;
    result[3] = lo;
    result[4] = hi;
  }
  AndroidBitmap_unlockPixels(env, render);
  jfloatArray out = env->NewFloatArray(7);
  if (out) env->SetFloatArrayRegion(out, 0, 7, result);
  return out;
}
