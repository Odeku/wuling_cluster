#pragma once

#include <cstddef>
#include <cstdint>
#include <algorithm>

// 0 is untouched, 1 is a candidate, 2 has at least one different Y, V or U.
struct StripChanges {
    static constexpr int stripW = 320;
    static constexpr int stripH = 16;
    static constexpr int width = 1280;
    static constexpr int height = 480;
    static constexpr int cols = width / stripW;
    static constexpr int count = cols * (height / stripH);
    uint8_t flags[count]{};
};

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

template<bool compare>
static inline bool convert16(const uint8_t* top, const uint8_t* bottom,
                             uint8_t* y0, uint8_t* y1, uint8_t* vu) {
    const uint8x16x4_t a = vld4q_u8(top);
    const uint8x16x4_t b = vld4q_u8(bottom);
    const auto first = luma16(a);
    const auto second = luma16(b);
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
    const auto packed = vcombine_u8(vzip1_u8(chroma.val[0], chroma.val[1]),
                                    vzip2_u8(chroma.val[0], chroma.val[1]));
    if constexpr (compare) {
        const auto diff = vorrq_u8(veorq_u8(vld1q_u8(y0), first), veorq_u8(vld1q_u8(y1), second));
        if (vmaxvq_u8(vorrq_u8(diff, veorq_u8(vld1q_u8(vu), packed))) == 0) return false;
    }
    vst1q_u8(y0, first);
    vst1q_u8(y1, second);
    vst1q_u8(vu, packed);
    return true;
}
#endif

static inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// One pass over the dirty pixels. The encoder and the system fallback share this
// exact NV21 buffer. Rectangles are validated and aligned to chroma pairs by JNI.
template<bool track>
inline void convertNv21(const uint8_t* base, int stride, int cropX, int cropY,
                        int cropW, int cropH, uint8_t* nv21, const int32_t* rects,
                        int rectCount, StripChanges* changes) {
    auto* yPlane = nv21;
    auto* vuPlane = nv21 + cropW * cropH;
    for (int k = 0; k < rectCount * 4; k += 4) {
        for (int j = rects[k + 1]; j < rects[k + 3]; j += 2) {
            const uint8_t* row0 = base + static_cast<size_t>(cropY + j) * stride + static_cast<size_t>(cropX) * 4;
            const uint8_t* row1 = row0 + stride;
            uint8_t* yOut0 = yPlane + static_cast<size_t>(j) * cropW;
            uint8_t* yOut1 = yOut0 + cropW;
            uint8_t* vuOut = vuPlane + static_cast<size_t>(j >> 1) * cropW;

            int i = rects[k];
            while (i < rects[k + 2]) {
                int endX = rects[k + 2];
                uint8_t* flag = nullptr;
                if constexpr (track) {
                    const int col = i / StripChanges::stripW;
                    endX = std::min(endX, (col + 1) * StripChanges::stripW);
                    flag = &changes->flags[j / StripChanges::stripH * StripChanges::cols + col];
                    if (*flag == 0) *flag = 1;
                }
#if defined(__aarch64__)
                if constexpr (track) {
                    if (*flag != 2) {
                        while (i + 16 <= endX) {
                            const bool changed = convert16<true>(row0 + i * 4, row1 + i * 4,
                                    yOut0 + i, yOut1 + i, vuOut + i);
                            i += 16;
                            if (changed) { *flag = 2; break; }
                        }
                    }
                }
                for (; i + 16 <= endX; i += 16)
                    convert16<false>(row0 + i * 4, row1 + i * 4, yOut0 + i, yOut1 + i, vuOut + i);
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
                    const auto a = clamp_u8(((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16);
                    const auto b = clamp_u8(((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16);
                    const auto c = clamp_u8(((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16);
                    const auto d = clamp_u8(((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16);
                    const int rAvg = (r00 + r01 + r10 + r11 + 2) >> 2;
                    const int gAvg = (g00 + g01 + g10 + g11 + 2) >> 2;
                    const int bAvg = (b00 + b01 + b10 + b11 + 2) >> 2;
                    const int v = ((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) >> 8) + 128;
                    const int u = ((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) >> 8) + 128;
                    const auto cr = clamp_u8(v);
                    const auto cb = clamp_u8(u);
                    if constexpr (track) {
                        if (*flag != 2 && (a != yOut0[i] || b != yOut0[i+1] ||
                            c != yOut1[i] || d != yOut1[i+1] || cr != vuOut[i] || cb != vuOut[i+1]))
                            *flag = 2;
                    }
                    yOut0[i] = a;
                    yOut0[i + 1] = b;
                    yOut1[i] = c;
                    yOut1[i + 1] = d;
                    vuOut[i] = cr;
                    vuOut[i + 1] = cb;
                }
            }
        }
    }
}
