#include <jni.h>
#include <android/bitmap.h>
#include <cstdint>
#if defined(__aarch64__)
#include <arm_neon.h>

// Exactly the scalar BT.601 arithmetic below, including rounding before chroma conversion.
static inline uint8x8_t luma8(uint8x8_t r, uint8x8_t g, uint8x8_t b) {
    uint16x8_t y = vmull_u8(r, vdup_n_u8(66));
    y = vmlal_u8(y, g, vdup_n_u8(129));
    y = vmlal_u8(y, b, vdup_n_u8(25));
    return vadd_u8(vrshrn_n_u16(y, 8), vdup_n_u8(16));
}

static inline uint8x16_t luma16(const uint8x16x4_t& src) {
    return vcombine_u8(
        luma8(vget_low_u8(src.val[0]), vget_low_u8(src.val[1]), vget_low_u8(src.val[2])),
        luma8(vget_high_u8(src.val[0]), vget_high_u8(src.val[1]), vget_high_u8(src.val[2])));
}

static inline uint8x8_t average2x2(uint8x16_t a, uint8x16_t b) {
    return vrshrn_n_u16(vpadalq_u8(vpaddlq_u8(a), b), 2);
}

static inline void convert16(const uint8_t* top, const uint8_t* bottom,
                             uint8_t* y0, uint8_t* y1, uint8_t* vu) {
    const uint8x16x4_t a = vld4q_u8(top);
    const uint8x16x4_t b = vld4q_u8(bottom);
    vst1q_u8(y0, luma16(a));
    vst1q_u8(y1, luma16(b));
    const uint8x8_t red = average2x2(a.val[0], b.val[0]);
    const uint8x8_t green = average2x2(a.val[1], b.val[1]);
    const uint8x8_t blue = average2x2(a.val[2], b.val[2]);
    // Add 128 before shifting so all intermediate values fit unsigned 16 bits.
    const uint16x8_t bias = vdupq_n_u16(128u << 8);
    uint16x8_t v = vmlal_u8(bias, red, vdup_n_u8(112));
    v = vmlsl_u8(v, green, vdup_n_u8(94));
    v = vmlsl_u8(v, blue, vdup_n_u8(18));
    uint16x8_t u = vmlal_u8(bias, blue, vdup_n_u8(112));
    u = vmlsl_u8(u, green, vdup_n_u8(74));
    u = vmlsl_u8(u, red, vdup_n_u8(38));
    const uint8x8x2_t chroma = {{vrshrn_n_u16(v, 8), vrshrn_n_u16(u, 8)}};
    vst2_u8(vu, chroma);
}
#endif

static inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

/**
 * 零拷贝锁定 Android RGBA_8888 Bitmap 并直接转换矩形区域 (cropX, cropY, cropW, cropH) 为 NV21 (YUV420SP)。
 * 严格按 BT.601 满幅/标准系数生成 Y + 交错 VU 平面，配合系统 native libjpeg-turbo 输出 Baseline SOF0 4:2:0 JPEG。
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_org_wulingcluster_renderer_NativeYuvConverter_bitmapRgbaToNv21(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject bitmap,
    jint cropX,
    jint cropY,
    jint cropW,
    jint cropH,
    jbyteArray outNv21,
    jintArray damage,
    jint rectCount
) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    if (cropX < 0 || cropY < 0 || cropW <= 0 || cropH <= 0 ||
        (cropW & 1) != 0 || (cropH & 1) != 0 ||
        cropW > 4096 || cropH > 2160 ||
        cropX > static_cast<int>(info.width) - cropW ||
        cropY > static_cast<int>(info.height) - cropH) {
        return JNI_FALSE;
    }

    const int ySize = cropW * cropH;
    const int totalSize = ySize + (ySize >> 1);
    if (env->GetArrayLength(outNv21) < totalSize) {
        return JNI_FALSE;
    }

    // Rects are relative to the output window, not the Android bitmap. Read and
    // validate them before locking either pixel buffer.
    jint rects[8 * 4] = {0, 0, cropW, cropH};
    if (rectCount != 0) {
        if (!damage || rectCount < 0 || rectCount > 8 ||
            env->GetArrayLength(damage) < rectCount * 4) return JNI_FALSE;
        env->GetIntArrayRegion(damage, 0, rectCount * 4, rects);
        if (env->ExceptionCheck()) return JNI_FALSE;
        for (int k = 0; k < rectCount * 4; k += 4) {
            auto* r = rects + k;
            if (((r[0] | r[1] | r[2] | r[3]) & 1) || r[0] < 0 || r[1] < 0 ||
                r[2] > cropW || r[3] > cropH || r[0] >= r[2] || r[1] >= r[3])
                return JNI_FALSE;
        }
    } else rectCount = 1;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return JNI_FALSE;
    }

    auto* nv21 = reinterpret_cast<uint8_t*>(env->GetPrimitiveArrayCritical(outNv21, nullptr));
    if (!nv21) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return JNI_FALSE;
    }

    const auto* base = reinterpret_cast<const uint8_t*>(pixels);
    const uint32_t stride = info.stride;
    uint8_t* yPlane = nv21;
    uint8_t* vuPlane = nv21 + ySize;

    // 按 2x2 块处理：一次算 4 个 Y 和 1 组 2x2 平均 V/U，缓存命中率极高
    for (int k = 0; k < rectCount * 4; k += 4) {
        for (int j = rects[k + 1]; j < rects[k + 3]; j += 2) {
            const uint8_t* row0 = base + static_cast<size_t>(cropY + j) * stride + static_cast<size_t>(cropX) * 4;
            const uint8_t* row1 = row0 + stride;
            uint8_t* yOut0 = yPlane + static_cast<size_t>(j) * cropW;
            uint8_t* yOut1 = yOut0 + cropW;
            uint8_t* vuOut = vuPlane + static_cast<size_t>(j >> 1) * cropW;

            int i = rects[k];
            const int endX = rects[k + 2];
#if defined(__aarch64__)
            for (; i + 16 <= endX; i += 16) {
                convert16(row0 + i * 4, row1 + i * 4, yOut0 + i, yOut1 + i, vuOut + i);
            }
#endif
            for (; i < endX; i += 2) {
                const uint8_t* p00 = row0 + i * 4;
                const uint8_t* p01 = p00 + 4;
                const uint8_t* p10 = row1 + i * 4;
                const uint8_t* p11 = p10 + 4;

                const int r00 = p00[0], g00 = p00[1], b00 = p00[2];
                const int r01 = p01[0], g01 = p01[1], b01 = p01[2];
                const int r10 = p10[0], g10 = p10[1], b10 = p10[2];
                const int r11 = p11[0], g11 = p11[1], b11 = p11[2];

                yOut0[i]     = clamp_u8(((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16);
                yOut0[i + 1] = clamp_u8(((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16);
                yOut1[i]     = clamp_u8(((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16);
                yOut1[i + 1] = clamp_u8(((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16);

                const int rAvg = (r00 + r01 + r10 + r11 + 2) >> 2;
                const int gAvg = (g00 + g01 + g10 + g11 + 2) >> 2;
                const int bAvg = (b00 + b01 + b10 + b11 + 2) >> 2;

                const int v = ((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) >> 8) + 128;
                const int u = ((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) >> 8) + 128;
                vuOut[i]     = clamp_u8(v);
                vuOut[i + 1] = clamp_u8(u);
            }
        }
    }

    env->ReleasePrimitiveArrayCritical(outNv21, nv21, 0);
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_wulingcluster_renderer_NativeYuvConverter_jpegMode(JNIEnv*, jobject) {
#if defined(CLUSTER_RGBA)
    return 2;
#elif defined(CLUSTER_TURBO)
    return 1;
#else
    return 0;
#endif
}
