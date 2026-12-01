// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/ism_pool_consumer.h"
#include "pool/iq_pool.h"

#include <jni.h>
#include <stdexcept>

sdr::IqPool& wp1IqPool(jlong handle);

namespace {
using namespace sdr;

struct Route {
    IqPool& pool;
    std::shared_ptr<IsmPoolConsumer> consumer;
    IqPool::Handle registration{};
    bool detached = false;
    std::optional<IqPool::ConsumerStats> lastWorkerStats;
    IsmPoolBatch copied;
};

Route& route(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed ISM pool route");
    return *reinterpret_cast<Route*>(handle);
}

void capacity(JNIEnv* env, jarray array, jsize minimum) {
    if (!array || env->GetArrayLength(array) < minimum)
        throw std::invalid_argument("ISM pool transfer buffer too small");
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

#define ISM_POOL_JNI(name) Java_dev_carpathian_sdr_IsmPoolNative_##name

extern "C" JNIEXPORT jlong JNICALL ISM_POOL_JNI(attach)(
    JNIEnv* env, jobject, jlong wp1, jint rate, jlong center, jint queueBlocks, jint usableBandwidth) {
    return guarded(env, [&] {
        auto result = std::make_unique<Route>(Route{
            wp1IqPool(wp1), std::make_shared<IsmPoolConsumer>(rate, center, queueBlocks, usableBandwidth), {}, false, {}, {}});
        const auto attachment = result->pool.attach(result->consumer);
        if (attachment.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("ISM pool attach failed");
        result->registration = attachment.handle;
        return reinterpret_cast<jlong>(result.release());
    });
}

extern "C" JNIEXPORT jint JNICALL ISM_POOL_JNI(read)(
    JNIEnv* env, jobject, jlong handle, jintArray types,
    jdoubleArray highs, jdoubleArray gaps, jintArray offsetsComplex, jlongArray timing,
    jshortArray fskValues, jintArray fskMeta, jlongArray fskCenters) {
    return guarded(env, [&]() -> jint {
        capacity(env, types, ism_detail::kMaxEvents);
        capacity(env, highs, ism_detail::kMaxEvents);
        capacity(env, gaps, ism_detail::kMaxEvents);
        capacity(env, offsetsComplex, ism_detail::kMaxEvents);
        capacity(env, timing, 6);
        capacity(env, fskValues, ism_detail::kFskChannels * ism_detail::kFskSamples);
        capacity(env, fskMeta, 4);
        capacity(env, fskCenters, ism_detail::kFskChannels);
        auto& r = route(handle);
        auto& batch = r.copied;
        if (!r.consumer->read(batch)) return -1;
        const auto& input = batch.input;
        const jlong stamp[]{jlong(batch.epoch), jlong(input.generation), input.centerHz,
                            input.sampleRate, jlong(input.first), jlong(input.first + input.count)};
        const auto& pulses = batch.pulses;
        env->SetIntArrayRegion(types, 0, pulses.count, pulses.types.data());
        if (env->ExceptionCheck()) return -1;
        env->SetDoubleArrayRegion(highs, 0, pulses.count, pulses.highs.data());
        if (env->ExceptionCheck()) return -1;
        env->SetDoubleArrayRegion(gaps, 0, pulses.count, pulses.gaps.data());
        if (env->ExceptionCheck()) return -1;
        env->SetIntArrayRegion(offsetsComplex, 0, pulses.count, pulses.offsetsComplex.data());
        if (env->ExceptionCheck()) return -1;
        env->SetLongArrayRegion(timing, 0, 6, stamp);
        if (env->ExceptionCheck()) return -1;
        const auto& fsk = batch.fsk;
        const jint fskStamp[]{fsk.channels, fsk.count, fsk.firstOffset, fsk.stride};
        const jlong centers[]{fsk.centers[0], fsk.centers[1]};
        env->SetIntArrayRegion(fskMeta, 0, 4, fskStamp);
        if (env->ExceptionCheck()) return -1;
        env->SetLongArrayRegion(fskCenters, 0, ism_detail::kFskChannels, centers);
        if (env->ExceptionCheck()) return -1;
        for (int c = 0; c < fsk.channels; ++c) {
            env->SetShortArrayRegion(fskValues, c * ism_detail::kFskSamples, fsk.count,
                                     fsk.values[c].data());
            if (env->ExceptionCheck()) return -1;
        }
        return pulses.count;
    });
}

extern "C" JNIEXPORT jboolean JNICALL ISM_POOL_JNI(current)(
    JNIEnv* env, jobject, jlong handle, jlong epoch) {
    return guarded(env, [&] { return route(handle).consumer->current(epoch); });
}

extern "C" JNIEXPORT jlong JNICALL ISM_POOL_JNI(epoch)(JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return jlong(route(handle).consumer->epoch()); });
}

extern "C" JNIEXPORT jboolean JNICALL ISM_POOL_JNI(reached)(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong through) {
    return guarded(env, [&] {
        const auto p = route(handle).consumer->progress();
        return through >= 0 && p && p->generation == uint32_t(generation) &&
               p->through >= uint64_t(through);
    });
}

extern "C" JNIEXPORT void JNICALL ISM_POOL_JNI(stats)(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    guarded(env, [&] {
        capacity(env, output, 15);
        auto& r = route(handle);
        snapshotWorker(r);
        const auto s = r.consumer->stats();
        const auto& w = r.lastWorkerStats;
        const jlong values[]{
            jlong(s.batches), jlong(s.pulseEvents), jlong(s.overflowBlocks),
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

extern "C" JNIEXPORT jboolean JNICALL ISM_POOL_JNI(detach)(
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

extern "C" JNIEXPORT void JNICALL ISM_POOL_JNI(retire)(JNIEnv* env, jobject, jlong handle) {
    guarded(env, [&] { route(handle).consumer->retire(); return true; });
}

extern "C" JNIEXPORT void JNICALL ISM_POOL_JNI(release)(JNIEnv*, jobject, jlong handle) {
    // After a detach timeout the pool still owns the worker's shared reference.
    delete reinterpret_cast<Route*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL ISM_POOL_JNI(waitSignal)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return reinterpret_cast<jlong>(&route(handle).consumer->outputSignal()); });
}
