#include "restart_encoder.h"
#include <jni.h>
#include <new>

// Each worker owns one encoder, also releasable when a long-lived service is idle.
static thread_local std::unique_ptr<RestartEncoder> worker;

extern "C" JNIEXPORT void JNICALL
Java_org_wulingcluster_renderer_NativeYuvConverter_releaseRestart(JNIEnv*, jobject) {
    worker.reset();
}

extern "C" JNIEXPORT jint JNICALL
Java_org_wulingcluster_renderer_NativeYuvConverter_encodeRestart(
    JNIEnv* env, jobject, jbyteArray nv21, jint quality, jbyteArray stripFlags,
    jbyteArray output, jintArray metrics) {
    if (env->GetArrayLength(metrics) < 3 ||
        env->GetArrayLength(nv21) < RestartEncoder::pixels * 3 / 2) return 0;
    StripChanges changes;
    if (stripFlags) {
        if (env->GetArrayLength(stripFlags) != StripChanges::count) return 0;
        env->GetByteArrayRegion(stripFlags, 0, StripChanges::count,
                                reinterpret_cast<jbyte*>(changes.flags));
        if (env->ExceptionCheck()) return 0;
    }
    if (!worker) worker.reset(new (std::nothrow) RestartEncoder());
    if (!worker || !worker->prepare(quality, stripFlags ? &changes : nullptr)) return 0;
    if (worker->changed()) {
        auto* input = env->GetPrimitiveArrayCritical(nv21, nullptr);
        if (!input) return 0;
        worker->gather(static_cast<const uint8_t*>(input));
        env->ReleasePrimitiveArrayCritical(nv21, input, JNI_ABORT);
    }
    if (!worker->compress()) return 0;
    const auto& bytes = worker->bytes();
    if (bytes.size() > static_cast<size_t>(env->GetArrayLength(output))) return 0;
    const jint totals[] = {worker->candidates(), worker->changed(), worker->duplicate() ? 1 : 0};
    env->SetIntArrayRegion(metrics, 0, 3, totals);
    // A matching baseline always has the same still-owned output buffer in FrameEncoder.
    if (!worker->duplicate())
        env->SetByteArrayRegion(output, 0, bytes.size(), reinterpret_cast<const jbyte*>(bytes.data()));
    return static_cast<jint>(bytes.size());
}
