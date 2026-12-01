// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/ais_pool_consumer.h"
#include "pool/iq_pool.h"

#include <jni.h>
#include <stdexcept>

sdr::IqPool& wp1IqPool(jlong handle);

namespace {
using namespace sdr;

struct Route {
    IqPool& pool;
    std::shared_ptr<AisPoolConsumer> consumer;
    IqPool::Handle registration{};
    bool detached = false;
    std::optional<IqPool::ConsumerStats> lastWorkerStats;
};

Route& route(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed AIS pool route");
    return *reinterpret_cast<Route*>(handle);
}

void capacity(JNIEnv* env, jarray array, jsize minimum) {
    if (!array || env->GetArrayLength(array) < minimum)
        throw std::invalid_argument("AIS pool transfer buffer too small");
}

template<class Fn>
auto guarded(JNIEnv* env, Fn fn) -> decltype(fn()) {
    try {
        return fn();
    } catch (const std::exception& error) {
        if (!env->ExceptionCheck())
            env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
        return {};
    }
}

void snapshotWorker(Route& r) {
    if (!r.detached)
        if (const auto worker = r.pool.consumerStats(r.registration)) r.lastWorkerStats = worker;
}
}

#define AIS_POOL_JNI(name) Java_dev_carpathian_sdr_AisPoolNative_##name

extern "C" JNIEXPORT jlong JNICALL AIS_POOL_JNI(attach)(
    JNIEnv* env, jobject, jlong wp1, jint rate, jlong center, jint queueBlocks) {
    return guarded(env, [&] {
        auto result = std::make_unique<Route>(Route{
            wp1IqPool(wp1), std::make_shared<AisPoolConsumer>(rate, center, queueBlocks), {}, false, {}});
        const auto attachment = result->pool.attach(result->consumer);
        if (attachment.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("AIS pool attach failed");
        result->registration = attachment.handle;
        return reinterpret_cast<jlong>(result.release());
    });
}

extern "C" JNIEXPORT jint JNICALL AIS_POOL_JNI(readV2)(
    JNIEnv* env, jobject, jlong handle, jbooleanArray levelsA, jbooleanArray levelsB,
    jintArray offsetsComplex, jlongArray timing,jbyteArray recovered) {
    return guarded(env, [&]() -> jint {
        capacity(env, levelsA, ais_detail::kLevelsPerChannel);
        capacity(env, levelsB, ais_detail::kLevelsPerChannel);
        capacity(env, offsetsComplex, ais_detail::kLevelsPerChannel);
        capacity(env, timing, 6);
        capacity(env,recovered,ais_detail::kRecoveryTransferBytes);
        AisPoolBatch batch;
        if (!route(handle).consumer->read(batch)) return -1;
        const auto& input = batch.input;
        const jlong stamp[]{jlong(batch.epoch), jlong(input.generation), input.centerHz,
                            input.sampleRate, jlong(input.first), jlong(input.first + input.count)};
        env->SetBooleanArrayRegion(levelsA, 0, batch.levelCount, batch.levelsA.data());
        if (env->ExceptionCheck()) return -1;
        env->SetBooleanArrayRegion(levelsB, 0, batch.levelCount, batch.levelsB.data());
        if (env->ExceptionCheck()) return -1;
        env->SetIntArrayRegion(offsetsComplex, 0, batch.levelCount, batch.offsetsComplex.data());
        if (env->ExceptionCheck()) return -1;
        env->SetLongArrayRegion(timing, 0, 6, stamp);
        env->SetByteArrayRegion(recovered,0,batch.recovered.size(),reinterpret_cast<const jbyte*>(batch.recovered.data()));
        return batch.levelCount;
    });
}

extern "C" JNIEXPORT jboolean JNICALL AIS_POOL_JNI(current)(
    JNIEnv* env, jobject, jlong handle, jlong epoch) {
    return guarded(env, [&] { return route(handle).consumer->current(epoch); });
}

extern "C" JNIEXPORT jlong JNICALL AIS_POOL_JNI(epoch)(JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return jlong(route(handle).consumer->epoch()); });
}

extern "C" JNIEXPORT jboolean JNICALL AIS_POOL_JNI(reached)(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong through) {
    return guarded(env, [&] {
        const auto p = route(handle).consumer->progress();
        return through >= 0 && p && p->generation == uint32_t(generation) &&
               p->through >= uint64_t(through);
    });
}

extern "C" JNIEXPORT void JNICALL AIS_POOL_JNI(stats)(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    guarded(env, [&] {
        capacity(env, output, 15);
        auto& r = route(handle);
        snapshotWorker(r);
        const auto s = r.consumer->stats();
        const auto& w = r.lastWorkerStats;
        const jlong values[]{
            jlong(s.batches), jlong(s.levelsPerChannel), jlong(s.overflowBlocks),
            jlong(s.overflowComplex), jlong(s.staleBlocks), jlong(s.staleComplex),
            jlong(s.rejectedBlocks), jlong(s.rejectedComplex), jlong(s.gaps),
            jlong(s.unlocated), jlong(s.poolSkippedBlocks), jlong(s.knownMissingComplex),
            w ? jlong(w->callbackFailures) : -1,
            w && w->workerCpuNs ? jlong(*w->workerCpuNs) : -1,
            w ? jlong(w->samples) : -1,
        };
        env->SetLongArrayRegion(output, 0, 15, values);
        return true;
    });
}

extern "C" JNIEXPORT jboolean JNICALL AIS_POOL_JNI(detach)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] {
        auto& r = route(handle);
        if (!r.detached) {
            snapshotWorker(r);
            r.detached = r.pool.detach(r.registration, std::chrono::milliseconds(250)) ==
                         IqPool::Completion::Complete;
        }
        return r.detached;
    });
}

extern "C" JNIEXPORT void JNICALL AIS_POOL_JNI(retire)(JNIEnv* env, jobject, jlong handle) {
    guarded(env, [&] { route(handle).consumer->retire(); return true; });
}

extern "C" JNIEXPORT void JNICALL AIS_POOL_JNI(release)(JNIEnv*, jobject, jlong handle) {
    // After a detach timeout the pool still owns the worker's shared reference.
    delete reinterpret_cast<Route*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL AIS_POOL_JNI(waitSignal)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return reinterpret_cast<jlong>(&route(handle).consumer->outputSignal()); });
}

extern "C" JNIEXPORT void JNICALL AIS_POOL_JNI(finishRecoveryV2)(JNIEnv* env,jobject,jlong handle,jbyteArray output) {
    guarded(env,[&] {
        capacity(env,output,ais_detail::kRecoveryTransferBytes);auto& r=route(handle);
        if(!r.detached)throw std::logic_error("AIS recovery tail requires detached worker");
        std::array<uint8_t,ais_detail::kRecoveryTransferBytes> bytes{};
        r.consumer->finishRecovery(bytes.data());
        env->SetByteArrayRegion(output,0,bytes.size(),reinterpret_cast<const jbyte*>(bytes.data()));return true;
    });
}
