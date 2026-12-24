// Optional benchmark backend. Each compositor thread owns one encoder and bounded output.
#include <android/bitmap.h>
#include <jni.h>
#include <turbojpeg.h>
#include <vector>
#ifdef __aarch64__
#include <arm_neon.h>
#endif

struct Encoder {
    tjhandle handle = tj3Init(TJINIT_COMPRESS);
    unsigned char* jpeg = nullptr;
    std::vector<unsigned char> chroma;
    ~Encoder() {
        if (jpeg) tj3Free(jpeg);
        if (handle) tj3Destroy(handle);
    }
};

extern "C" JNIEXPORT jint JNICALL
Java_org_wulingcluster_renderer_NativeYuvConverter_encodeTurbo(
    JNIEnv* env, jobject, jobject bitmap, jbyteArray nv21, jint x, jint y, jint w,
    jint h, jint quality, jbyteArray output) {
    if (w <= 0 || h <= 0 || w > 4096 || h > 2160 || ((w | h) & 1)) return 0;
    thread_local Encoder enc;
    auto tj = enc.handle;
    if (!tj || tj3Set(tj, TJPARAM_SUBSAMP, TJSAMP_420) ||
        tj3Set(tj, TJPARAM_QUALITY, quality) || tj3Set(tj, TJPARAM_FASTDCT, 1)) return 0;
    size_t size = 0;
    int rc;
#ifdef CLUSTER_RGBA
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || x < 0 || y < 0 ||
        x > static_cast<int>(info.width) - w || y > static_cast<int>(info.height) - h)
        return 0;
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    const auto* src = static_cast<unsigned char*>(pixels) + y * info.stride + x * 4;
    rc = tj3Compress8(tj, src, w, info.stride, h, TJPF_RGBA, &enc.jpeg, &size);
    AndroidBitmap_unlockPixels(env, bitmap);
#else
    const int n = w * h / 4;
    if (env->GetArrayLength(nv21) < n * 6) return 0;
    enc.chroma.resize(n * 2);
    auto* cb = enc.chroma.data();
    auto* cr = cb + n;
    auto* buf = env->GetByteArrayElements(nv21, nullptr);
    if (!buf) return 0;
    auto* luma = reinterpret_cast<unsigned char*>(buf);
    const auto* vu = luma + n * 4;
    int i = 0;
#ifdef __aarch64__
    for (; i + 16 <= n; i += 16) {
        const auto pair = vld2q_u8(vu + i * 2);
        vst1q_u8(cr + i, pair.val[0]);
        vst1q_u8(cb + i, pair.val[1]);
    }
#endif
    for (; i < n; ++i) {
        cr[i] = vu[2 * i];
        cb[i] = vu[2 * i + 1];
    }
    const unsigned char* planes[] = {luma, cb, cr};
    const int strides[] = {w, w / 2, w / 2};
    rc = tj3CompressFromYUVPlanes8(tj, planes, w, strides, h, &enc.jpeg, &size);
    env->ReleaseByteArrayElements(nv21, buf, JNI_ABORT);
#endif
    if (rc || size < 16 || size > static_cast<size_t>(env->GetArrayLength(output))) return 0;
    env->SetByteArrayRegion(output, 0, size, reinterpret_cast<jbyte*>(enc.jpeg));
    return static_cast<jint>(size);
}
