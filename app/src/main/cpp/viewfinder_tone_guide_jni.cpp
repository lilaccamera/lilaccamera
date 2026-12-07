// Per-pixel step of ViewfinderToneGuide: scales a render bitmap by a bilinear cell grid of code
// multipliers, never brightening where the blurred viewfinder luma nears its clip.
#include <algorithm>
#include <android/bitmap.h>
#include <cstdint>
#include <jni.h>
#include <vector>

namespace {

float Smooth(float t) { return t * t * (3.f - 2.f * t); }

template <typename Pixel, typename Scale>
void ScaleRows(uint8_t* pixels, const AndroidBitmapInfo& info, const float* cells, int gx, int gy,
               const float* vf, int vw, int vh, Scale scale) {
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
    const float* vf_row = vf + std::min(static_cast<int>(static_cast<int64_t>(y) * vh / h), vh - 1) * vw;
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

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hinnka_mycamera_raw_ViewfinderToneGuide_scaleNative(
    JNIEnv* env, jobject /* thiz */, jobject bitmap, jfloatArray cell_factors, jint gx, jint gy,
    jfloatArray viewfinder_luma, jint vw, jint vh) {
  AndroidBitmapInfo info;
  if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
  if (info.format != ANDROID_BITMAP_FORMAT_RGBA_F16 && info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
    return JNI_FALSE;
  }
  if (env->GetArrayLength(cell_factors) < gx * gy || env->GetArrayLength(viewfinder_luma) < vw * vh) {
    return JNI_FALSE;
  }
  void* pixels = nullptr;
  if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
  jfloat* cells = env->GetFloatArrayElements(cell_factors, nullptr);
  jfloat* vf = env->GetFloatArrayElements(viewfinder_luma, nullptr);
  auto* bytes = static_cast<uint8_t*>(pixels);
  if (info.format == ANDROID_BITMAP_FORMAT_RGBA_F16) {
    ScaleRows<__fp16>(bytes, info, cells, gx, gy, vf, vw, vh, [](__fp16* p, float k) {
      for (int c = 0; c < 3; ++c) p[c] = static_cast<__fp16>(static_cast<float>(p[c]) * k);
    });
  } else {
    ScaleRows<uint8_t>(bytes, info, cells, gx, gy, vf, vw, vh, [](uint8_t* p, float k) {
      for (int c = 0; c < 3; ++c) p[c] = static_cast<uint8_t>(std::min(p[c] * k + .5f, 255.f));
    });
  }
  env->ReleaseFloatArrayElements(viewfinder_luma, vf, JNI_ABORT);
  env->ReleaseFloatArrayElements(cell_factors, cells, JNI_ABORT);
  AndroidBitmap_unlockPixels(env, bitmap);
  return JNI_TRUE;
}
