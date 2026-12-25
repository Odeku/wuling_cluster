// Host regression using the same conversion and libjpeg-turbo API as the NDK build.
#include "restart_encoder.h"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <random>

using E = RestartEncoder;
using Bytes = std::vector<uint8_t>;

static void compare(const Bytes& nv, E& cached, const StripChanges* changes, int quality,
                    int expected) {
    assert(cached.prepare(quality, changes));
    cached.gather(nv.data());
    assert(cached.changed() == expected);
    assert(cached.compress());
    if (expected == 0) assert(cached.duplicate());
    E full;
    assert(full.prepare(quality, nullptr));
    full.gather(nv.data());
    assert(full.compress());
    assert(full.bytes() == cached.bytes());
}

int main() {
    E cached;
    const int stride = E::width * 4 + 16;
    Bytes rgba(stride * E::height, 0), nv(E::pixels * 3 / 2), full(nv);
    std::mt19937 rng(42);
    const int32_t big[] = {0,0,E::width,E::height};
    const auto convert = [&](const int32_t* rects, int count) {
        StripChanges changes;
        const auto previous = nv;
        convertNv21<true>(rgba.data(), stride, 0, 0, E::width, E::height, nv.data(),
                          rects, count, &changes);
        convertNv21<false>(rgba.data(), stride, 0, 0, E::width, E::height, full.data(),
                           big, 1, nullptr);
        assert(full == nv);
        // Independent oracle scans the entire Y and VU planes, including unchanged pixels.
        bool changed[StripChanges::count]{};
        for (int i = 0; i < E::pixels * 3 / 2; ++i) {
            if (previous[i] == nv[i]) continue;
            int row = i < E::pixels ? i / E::width : (i - E::pixels) / E::width * 2;
            changed[(row / 16) * 4 + (i % E::width) / 320] = true;
        }
        for (int i = 0; i < StripChanges::count; ++i)
            assert((changes.flags[i] == 2) == changed[i]);
        return changes;
    };
    convert(big, 1);
    for (int frame = 0; frame < 160; ++frame) {
        const int quality = frame < 80 ? 78 : 89;
        const int x = (rng() % 1120) & ~1, y = (rng() % 398) & ~1;
        const int32_t rects[] = {x, y, x+160, y+82, 1278, 478, 1280, 480};
        for (int j = 0; j < 82; ++j) {
            const uint8_t g = uint8_t(rng()), b = uint8_t(rng());
            auto* start = rgba.data() + (y+j)*stride + x*4;
            for (int i = 0; i < 160; ++i) {
                start[i*4] = uint8_t(frame+16);
                start[i*4+1] = g;
                start[i*4+2] = b;
            }
        }
        rgba[(E::height-1)*stride + (E::width-1)*4] = uint8_t(frame);
        const auto changes = convert(rects, 2);
        const int expected = std::count(changes.flags, changes.flags + StripChanges::count, 2);
        assert(expected < 20);
        compare(nv, cached, &changes, quality, frame == 0 || frame == 80 ? 120 : expected);
    }
    auto changes = convert(big, 1);
    compare(nv, cached, &changes, 89, 0);
    assert(cached.candidates() == 120);
    for (const int i : {0, E::pixels-1, E::pixels, E::pixels+1, int(nv.size())-1}) {
        nv[i] ^= 255;
        changes = convert(big, 1);  // stale Y, V or U, even if the other planes match
        assert(std::count(changes.flags, changes.flags + StripChanges::count, 2) == 1);
        nv[i] ^= 255;
        compare(nv, cached, &changes, 89, 1);
        nv[i] ^= 255;
        compare(nv, cached, &changes, 89, 1);
    }
    changes = {};
    std::fill_n(changes.flags, 60, 2);
    compare(nv, cached, &changes, 89, 60);
    changes.flags[60] = 2;
    assert(!cached.prepare(89, &changes) && !cached.duplicate());
    compare(nv, cached, &changes, 89, 120);
    changes.flags[1] = 3;
    assert(!cached.prepare(89, &changes));
    assert(!cached.prepare(0, nullptr));
    assert(!cached.prepare(101, nullptr));

    std::fill(nv.begin(), nv.end(), 128);
    compare(nv, cached, nullptr, 89, 120);
    changes = {};
    changes.flags[5] = 2;
    nv[E::width * 16 + 320] = 129;
    compare(nv, cached, &changes, 89, 1);
    assert(cached.duplicate()); // quantized away
    nv[E::width * 16 + 320] = 220;
    compare(nv, cached, &changes, 89, 1);
    assert(!cached.duplicate());
    compare(nv, cached, nullptr, 89, 120);
    assert(!cached.duplicate());
    std::puts("160/160 fused NV21 and incremental JPEGs match full frames; boundaries and resets passed");
}
