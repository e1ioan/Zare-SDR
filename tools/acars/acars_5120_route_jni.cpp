// Test-only instrumentation of the exact production route translation unit.
#include "../../app/src/main/cpp/acars_pool_route_jni.cpp"

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_Acars5120Probe_snapshot(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    auto& r = route(handle);
    const auto worker = r.pool.consumerStats(r.registration);
    if (!worker) return;
    const jlong values[]{
        worker->workerCpuNs ? jlong(*worker->workerCpuNs) : -1,
        jlong(worker->samples), jlong(worker->maxLagBlocks), jlong(worker->skippedBlocks),
        jlong(worker->callbackFailures), jlong(worker->knownMissingSamples),
    };
    env->SetLongArrayRegion(output, 0, 6, values);
}
