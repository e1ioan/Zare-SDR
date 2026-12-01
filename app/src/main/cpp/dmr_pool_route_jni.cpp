// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/dmr_pool_consumer.h"
#include "pool/iq_pool.h"

#include <jni.h>
#include <chrono>
#include <stdexcept>

sdr::IqPool& wp1PoolForDmr(jlong handle);

namespace {
using namespace sdr;
struct Route {
    IqPool& pool;
    std::shared_ptr<DmrPoolConsumer> consumer;
    IqPool::Handle registration{};
    bool detached = false;
};

Route& route(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed DMR pool route");
    return *reinterpret_cast<Route*>(handle);
}

void capacity(JNIEnv* env, jarray array, jsize count) {
    if (!array || env->GetArrayLength(array) < count)
        throw std::invalid_argument("DMR pool transfer buffer too small");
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
}

#define DMR_POOL_JNI(name) Java_dev_carpathian_sdr_DmrPoolNative_##name

extern "C" JNIEXPORT jlong JNICALL DMR_POOL_JNI(attach)(
    JNIEnv* env, jobject, jlong wp1, jint rate, jlong center, jlong channel, jint queueBlocks) {
    return guarded(env, [&] {
        auto& pool = wp1PoolForDmr(wp1);
        auto result = std::make_unique<Route>(Route{
            pool, std::make_shared<DmrPoolConsumer>(
                zare::DmrIqSource{"pool", "pool", rate, center, channel, {}}, queueBlocks)});
        const auto attachment = pool.attach(result->consumer);
        if (attachment.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("DMR pool attach failed");
        result->registration = attachment.handle;
        return reinterpret_cast<jlong>(result.release());
    });
}

extern "C" JNIEXPORT jint JNICALL DMR_POOL_JNI(read)(
    JNIEnv* env, jobject, jlong handle, jshortArray pcm, jlongArray timing) {
    return guarded(env, [&]() -> jint {
        capacity(env, pcm, zare::DmrDiscriminatorBlock::Capacity);
        capacity(env, timing, 9);
        DmrPoolBatch batch;
        if (!route(handle).consumer->read(batch)) return -1;
        const auto& b = batch;
        const jlong stamp[]{jlong(b.epoch), jlong(b.input.generation), b.input.centerHz,
                            b.input.sampleRate, jlong(b.origin), jlong(b.audio.first),
                            jlong(b.input.first), jlong(b.input.first + b.input.count),
                            jlong(b.input.sourceFormat)};
        env->SetShortArrayRegion(pcm, 0, b.audio.count, b.audio.pcm.data());
        if (!env->ExceptionCheck()) env->SetLongArrayRegion(timing, 0, 9, stamp);
        return b.audio.count;
    });
}

extern "C" JNIEXPORT jboolean JNICALL DMR_POOL_JNI(current)(
    JNIEnv* env, jobject, jlong handle, jlong epoch) {
    return guarded(env, [&] { return route(handle).consumer->current(epoch); });
}

extern "C" JNIEXPORT jlong JNICALL DMR_POOL_JNI(epoch)(JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return jlong(route(handle).consumer->epoch()); });
}

extern "C" JNIEXPORT jboolean JNICALL DMR_POOL_JNI(reached)(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong through) {
    return guarded(env, [&] {
        const auto progress = route(handle).consumer->progress();
        return through >= 0 && progress && progress->generation == uint32_t(generation) &&
               progress->through >= uint64_t(through);
    });
}

extern "C" JNIEXPORT jboolean JNICALL DMR_POOL_JNI(stats)(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    return guarded(env, [&] {
        capacity(env, output, 13);
        auto& r = route(handle);
        const auto s = r.consumer->stats();
        const auto worker = r.detached ? std::nullopt : r.pool.consumerStats(r.registration);
        const jlong values[]{jlong(s.publishedBlocks), jlong(s.publishedPcm),
            jlong(s.overflowBlocks), jlong(s.overflowComplex), jlong(s.staleBlocks),
            jlong(s.staleComplex), jlong(s.rejectedBlocks), jlong(s.rejectedComplex),
            jlong(s.gapCount), jlong(s.unlocatedGaps), jlong(s.poolSkippedBlocks),
            jlong(s.knownMissingComplex), worker ? jlong(worker->callbackFailures) : -1,
            worker && worker->workerCpuNs ? jlong(*worker->workerCpuNs) : -1};
        env->SetLongArrayRegion(output, 0, std::min<jsize>(env->GetArrayLength(output), 14), values);
        return !env->ExceptionCheck();
    });
}

extern "C" JNIEXPORT jboolean JNICALL DMR_POOL_JNI(detach)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] {
        auto& r = route(handle);
        if (!r.detached)
            r.detached = r.pool.detach(r.registration, std::chrono::milliseconds(250)) ==
                         IqPool::Completion::Complete;
        return r.detached;
    });
}

extern "C" JNIEXPORT jboolean JNICALL DMR_POOL_JNI(retire)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] {
        route(handle).consumer->retire();
        return true;
    });
}

extern "C" JNIEXPORT void JNICALL DMR_POOL_JNI(release)(JNIEnv*, jobject, jlong handle) {
    // If detach timed out, the pool still owns the callback and its buffers.
    delete reinterpret_cast<Route*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL DMR_POOL_JNI(waitSignal)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return reinterpret_cast<jlong>(&route(handle).consumer->outputSignal()); });
}
