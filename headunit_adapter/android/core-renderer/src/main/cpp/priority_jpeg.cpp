#include "priority_jpeg.h"

#include <algorithm>
#include <cstring>

namespace {
constexpr int kWidth = 1280;
constexpr int kHeight = 480;
constexpr uint8_t zigzag[64] = {
     0,  1,  8, 16,  9,  2,  3, 10, 17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
};

// JPEG Annex K example matrices in transmission order. They set the
// background AC steps only. The actual DQT in the file is unity everywhere.
constexpr uint8_t luma[64] = {
    16, 11, 12, 14, 12, 10, 16, 14, 13, 14, 18, 17, 16, 19, 24, 40,
    26, 24, 22, 22, 24, 49, 35, 37, 29, 40, 58, 51, 61, 60, 57, 51,
    56, 55, 64, 72, 92, 78, 64, 68, 87, 69, 55, 56, 80, 109, 81, 87,
    95, 98, 103, 104, 103, 62, 77, 113, 121, 112, 100, 120, 92, 101, 103, 99,
};
constexpr uint8_t chroma[64] = {
    17, 18, 18, 24, 21, 24, 47, 26, 26, 47, 99, 66, 56, 66, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99, 99,
};

// Standard baseline Huffman definitions (Annex K). Each starts with the
// sixteen code-length counts followed by symbols in canonical order.
constexpr uint8_t dcY[] = {
     0,  1,  5,  1,  1,  1,  1,  1,  1,  0,  0,  0,  0,  0,  0,  0,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b,
};
constexpr uint8_t acY[] = {
     0,  2,  1,  3,  3,  2,  4,  3,  5,  5,  4,  4,  0,  0,  1, 125,
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};
constexpr uint8_t dcC[] = {
     0,  3,  1,  1,  1,  1,  1,  1,  1,  1,  1,  0,  0,  0,  0,  0,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b,
};
constexpr uint8_t acC[] = {
     0,  2,  1,  2,  4,  4,  3,  4,  7,  5,  4,  4,  0,  1,  2, 119,
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
};

struct Code {
    uint16_t value;
    uint8_t count;
};

struct Codes {
    Code bySymbol[256]{};

    constexpr explicit Codes(const uint8_t* spec) {
        int v = 0;
        int symbol = 16;
        for (int n = 1; n <= 16; ++n) {
            for (int k = 0; k < spec[n - 1]; ++k)
                bySymbol[spec[symbol++]] = {static_cast<uint16_t>(v++), static_cast<uint8_t>(n)};
            v <<= 1;
        }
    }
};

constexpr Codes yDC(dcY), yAC(acY), cDC(dcC), cAC(acC);

struct Writer {
    uint8_t* dst;
    size_t capacity;
    size_t size = 0;
    uint64_t bits = 0;
    int pending = 0;
    bool overflow = false;

    void byte(uint8_t b) {
        if (size < capacity) dst[size++] = b;
        else overflow = true;
    }

    void marker(uint8_t m) {
        byte(0xff);
        byte(m);
    }

    void word(int n) {
        byte(static_cast<uint8_t>(n >> 8));
        byte(static_cast<uint8_t>(n));
    }

    template<size_t N>
    void dht(uint8_t id, const uint8_t (&spec)[N]) {
        marker(0xc4);
        word(3 + N);
        byte(id);
        for (uint8_t b : spec) byte(b);
    }

    void header() {
        marker(0xd8); // SOI
        marker(0xe0); // JFIF 1.01
        word(16);
        constexpr uint8_t jfif[] = {'J','F','I','F',0,1,1,0,0,1,0,1,0,0};
        for (uint8_t b : jfif) byte(b);
        for (int id = 0; id <= 1; ++id) {
            marker(0xdb);
            word(67);
            byte(id);
            for (int i = 0; i < 64; ++i) byte(1);
        }
        marker(0xc0); // SOF0: 8-bit YCbCr, 2x2 Y and one Cb/Cr each
        word(17);
        byte(8);
        word(kHeight);
        word(kWidth);
        constexpr uint8_t components[] = {3, 1,0x22,0, 2,0x11,1, 3,0x11,1};
        for (uint8_t b : components) byte(b);
        dht(0x00, dcY);
        dht(0x10, acY);
        dht(0x01, dcC);
        dht(0x11, acC);
        marker(0xda); // One interleaved sequential scan
        word(12);
        constexpr uint8_t scan[] = {3, 1,0x00, 2,0x11, 3,0x11, 0,63,0};
        for (uint8_t b : scan) byte(b);
    }

    // At most 16 Huffman and 11 amplitude bits arrive per symbol.
    void put(uint32_t value, int n) {
        bits = (bits << n) | value;
        pending += n;
        while (pending >= 8) {
            pending -= 8;
            const auto b = static_cast<uint8_t>(bits >> pending);
            byte(b);
            if (b == 0xff) byte(0);
        }
    }

    void symbol(Code c) { put(c.value, c.count); }

    void amplitude(const Codes& table, int run, int v) {
        const unsigned magnitude = static_cast<unsigned>(v < 0 ? -v : v);
#if defined(__GNUC__) || defined(__clang__)
        const int n = magnitude ? 32 - __builtin_clz(magnitude) : 0;
#else
        int n = 0;
        for (unsigned x = magnitude; x; x >>= 1) ++n;
#endif
        const auto code = table.bySymbol[(run << 4) | n];
        const unsigned suffix = v < 0 ? ((1u << n) - 1 - magnitude) : magnitude;
        put((static_cast<uint32_t>(code.value) << n) | suffix, code.count + n);
    }

    void finish() {
        if (pending) put((1u << (8 - pending)) - 1, 8 - pending);
        marker(0xd9);
    }
};

// Orthonormal 8-point DCT with Q13 cosine weights. The first pass saves
// four fractional bits. Transposing each pass restores row-major output.
template<int shift>
inline void pass(const int16_t* src, int16_t* dst) {
    constexpr int c1 = 4017, c2 = 3784, c3 = 3406, c4 = 2896;
    constexpr int c5 = 2276, c6 = 1567, c7 = 799;
    const auto round = [](int n) { return static_cast<int16_t>((n + (1 << (shift - 1))) >> shift); };
    for (int x = 0; x < 8; ++x) {
        const auto* p = src + x;
        auto* row = dst + 8 * x;
        const int a = p[0] + p[56], b = p[8] + p[48], c = p[16] + p[40], d = p[24] + p[32];
        const int e = p[0] - p[56], f = p[8] - p[48], g = p[16] - p[40], h = p[24] - p[32];
        row[0] = round(c4 * ((a + d) + (b + c)));
        row[4] = round(c4 * ((a + d) - (b + c)));
        row[2] = round(c2 * (a - d) + c6 * (b - c));
        row[6] = round(c6 * (a - d) - c2 * (b - c));
        row[1] = round(c1 * e + c3 * f + c5 * g + c7 * h);
        row[3] = round(c3 * e - c7 * f - c1 * g - c5 * h);
        row[5] = round(c5 * e - c1 * f + c7 * g + c3 * h);
        row[7] = round(c7 * e - c5 * f + c3 * g - c1 * h);
    }
}

// Lossy background AC is quantized and reconstructed before coding.
// A 20-bit reciprocal is exact for integer division here: numerator <=
// 1151, step <= 255, hence the reciprocal error is less than 1 / step.
struct Step {
    int q;
    int reciprocal;

    int apply(int value) const {
        const int magnitude = value < 0 ? -value : value;
        const int rounded = ((magnitude + q / 2) * reciprocal) >> 20;
        return value < 0 ? -rounded * q : rounded * q;
    }
};

void makeSteps(Step* steps, const uint8_t* base, int quality) {
    const int scale = quality < 50 ? 5000 / quality : 200 - 2 * quality;
    for (int i = 0; i < 64; ++i) {
        const int q = std::clamp((base[i] * scale + 50) / 100, 1, 255);
        steps[i] = {q, ((1 << 20) + q - 1) / q};
    }
}

inline uint64_t load64(const uint8_t* p) {
    uint64_t value;
    std::memcpy(&value, p, sizeof(value));
    return value;
}

// Most dashboard backgrounds are flat. Test 8 samples per load (the two
// interleaved components together for NV21) and bypass both transforms.
template<bool vu>
inline bool flat(const uint8_t* src) {
    uint64_t repeat;
    if constexpr (vu) {
        uint16_t pair;
        std::memcpy(&pair, src, sizeof(pair));
        repeat = 0x0001000100010001ULL * pair;
    } else {
        repeat = 0x0101010101010101ULL * src[0];
    }
    for (int y = 0; y < 8; ++y) {
        const auto* row = src + y * kWidth;
        if (load64(row) != repeat) return false;
        if constexpr (vu) if (load64(row + 8) != repeat) return false;
    }
    return true;
}

template<bool color>
inline void emitDC(Writer& w, int& predictor, int dc) {
    const int value = std::clamp(dc, -1024, 1023);
    w.amplitude(color ? cDC : yDC, 0, value - predictor);
    predictor = value;
}

template<bool color>
void block(Writer& w, const uint8_t* src, bool uniform, int& predictor, const Step* quant) {
    const Codes& table = color ? cAC : yAC;
    if (uniform) {
        emitDC<color>(w, predictor, (int(src[0]) - 128) * 8);
        w.symbol(table.bySymbol[0]);
        return;
    }

    alignas(16) int16_t data[64], scratch[64];
    for (int y = 0; y < 8; ++y) {
        const auto* row = src + y * kWidth;
        for (int x = 0; x < 8; ++x)
            data[y * 8 + x] = static_cast<int16_t>(int(row[x * (color ? 2 : 1)]) - 128);
    }
    pass<9>(data, scratch);
    pass<17>(scratch, data);
    // Keep DC at full precision everywhere to avoid steps at mask boundaries.
    emitDC<color>(w, predictor, data[0]);
    int zeros = 0;
    for (int k = 1; k < 64; ++k) {
        int v = data[zigzag[k]];
        if (quant) v = quant[k].apply(v);
        if (!v) {
            ++zeros;
            continue;
        }
        while (zeros >= 16) {
            w.symbol(table.bySymbol[0xf0]);
            zeros -= 16;
        }
        // Reconstructed AC can overshoot. Baseline AC allows ten magnitude bits.
        w.amplitude(table, zeros, std::clamp(v, -1023, 1023));
        zeros = 0;
    }
    if (zeros) w.symbol(table.bySymbol[0]);
}
}  // namespace

bool encodePriorityJpeg(const uint8_t* nv21, int width, int height, const uint8_t* mask,
                        int quality, uint8_t* dst, size_t capacity, size_t* length) {
    if (!length) return false;
    *length = 0;
    if (!nv21 || !mask || !dst || width != kWidth || height != kHeight ||
        quality < 1 || quality > 100 || capacity == 0) return false;
    Writer w{dst, capacity};
    w.header();
    if (w.overflow) return false;
    Step ySteps[64], cSteps[64];
    makeSteps(ySteps, luma, quality);
    makeSteps(cSteps, chroma, quality);
    int yDCValue = 0, cbDCValue = 0, crDCValue = 0;
    const auto* vuPlane = nv21 + kWidth * kHeight;
    for (int y = 0; y < kHeight; y += 16) {
        for (int x = 0; x < kWidth; x += 16) {
            const bool exact = *mask++ != 0 || quality == 100;
            const Step* qy = exact ? nullptr : ySteps;
            const Step* qc = exact ? nullptr : cSteps;
            const auto* pixel = nv21 + y * kWidth + x;
            for (int dy : {0, 8}) {
                for (int dx : {0, 8}) {
                    const auto* src = pixel + dy * kWidth + dx;
                    block<false>(w, src, flat<false>(src), yDCValue, qy);
                }
            }
            // NV21 stores Cr first. JPEG interleaves Cb, then Cr.
            const auto* vu = vuPlane + (y / 2) * kWidth + x;
            const bool uniform = flat<true>(vu);
            block<true>(w, vu + 1, uniform, cbDCValue, qc);
            block<true>(w, vu, uniform, crDCValue, qc);
            if (w.overflow) return false;
        }
    }
    w.finish();
    if (w.overflow) return false;
    *length = w.size;
    return true;
}
