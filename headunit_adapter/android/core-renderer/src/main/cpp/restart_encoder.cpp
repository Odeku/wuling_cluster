#include "restart_encoder.h"

#include <algorithm>
#include <cstring>
#include <new>
#ifdef __aarch64__
#include <arm_neon.h>
#endif

RestartEncoder::RestartEncoder()
    : codec(tj3Init(TJINIT_COMPRESS)) {
    output.reserve(capacity);
}

RestartEncoder::~RestartEncoder() {
    if (jpeg) tj3Free(jpeg);
    if (codec) tj3Destroy(codec);
}

bool RestartEncoder::prepare(int quality, const StripChanges* changes) {
    seed = !valid || quality != lastQuality || !changes;
    valid = false;
    baseline.reset();
    selectedCount = candidateCount = 0;
    if (!codec || quality < 1 || quality > 100) return false;
    for (int i = 0; i < total; ++i) {
        const int state = seed ? 2 : changes->flags[i];
        if (state > 2) return false;
        if (state) ++candidateCount;
        if (state == 2) selected[selectedCount++] = i;
    }
    if (seed) {
        baseline.reset(new (std::nothrow) uint8_t[pixels * 3 / 2]);
        if (!baseline) return false;
    } else {
        if (!candidateCount || selectedCount > total / 2) return false;
        if (selectedCount && !scratch) {
            scratch.reset(new (std::nothrow) uint8_t[pixels * 3 / 4]);
            if (!scratch) return false;
        }
    }
    newBytes = seed;
    lastQuality = quality;
    return true;
}

static void splitVU(const uint8_t* src, uint8_t* cb, uint8_t* cr, int n) {
    int i = 0;
#ifdef __aarch64__
    for (; i + 16 <= n; i += 16) {
        const auto vu = vld2q_u8(src + i * 2);
        vst1q_u8(cr + i, vu.val[0]);
        vst1q_u8(cb + i, vu.val[1]);
    }
#endif
    for (; i < n; ++i) {
        cr[i] = src[2 * i];
        cb[i] = src[2 * i + 1];
    }
}

void RestartEncoder::gather(const uint8_t* nv21) {
    if (!selectedCount) return;
    const int area = selectedCount * stripW * stripH;
    auto* y = seed ? baseline.get() : scratch.get();
    auto* cb = y + area;
    auto* cr = cb + area / 4;
    if (seed) {
        std::memcpy(y, nv21, pixels);
        splitVU(nv21 + pixels, cb, cr, pixels / 4);
        return;
    }
    // Conversion already compared both planes against the previous NV21 pixels.
    for (int i = 0; i < selectedCount; ++i) {
        const int left = (selected[i] % cols) * stripW;
        const int top = (selected[i] / cols) * stripH;
        for (int j = 0; j < stripH; ++j) {
            std::memcpy(y, nv21 + width * (top + j) + left, stripW);
            y += stripW;
        }
        for (int j = 0; j < stripH / 2; ++j) {
            splitVU(nv21 + pixels + width * (top / 2 + j) + left, cb, cr, stripW / 2);
            cb += stripW / 2;
            cr += stripW / 2;
        }
    }
}

// Only parse the output of our own compressor. Keep the original full-image
// header. Reject any table/configuration change other than the two dimensions.
bool RestartEncoder::parse(size_t size, int w, int h) {
    const auto word = [&](size_t i) { return (jpeg[i] << 8) | jpeg[i + 1]; };
    if (size < 16 || size > capacity || word(0) != 0xffd8 || word(size - 2) != 0xffd9)
        return false;
    size_t start = 2, dims = 0;
    bool dri = false;
    while (start + 4 <= size - 2) {
        const int marker = word(start);
        const int len = word(start + 2);
        if (len < 2 || start + 2 + len > size - 2) return false;
        if (marker == 0xffc0) {
            dims = start + 5;
            if (len != 17 || word(dims) != h || word(dims + 2) != w ||
                jpeg[start + 11] != 0x22) return false;
        }
        if (marker == 0xffdd) dri = len == 4 && word(start + 4) == interval;
        start += 2 + len;
        if (marker == 0xffda) break;
    }
    if (!dri || !dims || start >= size - 2) return false;
    if (seed) {
        header.assign(jpeg, jpeg + start);
    } else if (header.size() != start || std::memcmp(header.data(), jpeg, dims) ||
               std::memcmp(header.data() + dims + 4, jpeg + dims + 4, start - dims - 4)) {
        return false;
    }
    size_t from = start;
    int n = 0;
    for (size_t pos = start; pos + 1 < size; ++pos) {
        if (jpeg[pos] != 0xff) continue;
        const uint8_t marker = jpeg[pos + 1];
        if (marker == 0) { ++pos; continue; }  // stuffed FF
        const bool last = n + 1 == selectedCount;
        if (n >= selectedCount || pos <= from ||
            marker != (last ? 0xd9 : 0xd0 + (n & 7)) ||
            (last && pos + 2 != size)) return false;
        auto& part = parts[selected[n++]];
        if (seed || part.size() != pos - from ||
            std::memcmp(part.data(), jpeg + from, pos - from)) {
            part.assign(jpeg + from, jpeg + pos);
            newBytes = true;
        }
        from = pos + 2;
        ++pos;
    }
    return n == selectedCount && from == size;
}

bool RestartEncoder::compress() {
    if (!selectedCount) {
        valid = !output.empty();
        return valid;
    }
    const int w = seed ? width : stripW;
    const int h = seed ? height : stripH * selectedCount;
    auto full = std::move(baseline);  // release even if libjpeg or parsing fails
    const auto* y = seed ? full.get() : scratch.get();
    const int area = w * h;
    const uint8_t* planes[] = {y, y + area, y + area + area / 4};
    const int strides[] = {w, w / 2, w / 2};
    size_t size = 0;
    if (tj3Set(codec, TJPARAM_SUBSAMP, TJSAMP_420) ||
        tj3Set(codec, TJPARAM_QUALITY, lastQuality) ||
        tj3Set(codec, TJPARAM_FASTDCT, 1) ||
        tj3Set(codec, TJPARAM_RESTARTBLOCKS, interval) ||
        tj3CompressFromYUVPlanes8(codec, planes, w, strides, h, &jpeg, &size) ||
        !parse(size, w, h)) return false;

    // Different NV21 values can quantize to the same JPEG.
    if (!newBytes) {
        valid = true;
        return true;
    }
    output.assign(header.begin(), header.end());
    for (int i = 0; i < total; ++i) {
        const auto& part = parts[i];
        if (part.empty() || output.size() + part.size() + 2 > capacity) return false;
        output.insert(output.end(), part.begin(), part.end());
        output.push_back(0xff);
        output.push_back(i == total - 1 ? 0xd9 : 0xd0 + (i & 7));
    }
    valid = true;
    return true;
}
