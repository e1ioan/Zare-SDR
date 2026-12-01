// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/wenet_pool_consumer.h"
#include "pool/iq_pool.h"

#include <jni.h>
#include <stdexcept>
#include <cmath>
#include <limits>

sdr::IqPool& wp1IqPool(jlong handle);

namespace {
using namespace sdr;

struct Route {
    IqPool& pool;
    std::shared_ptr<WenetPoolConsumer> consumer;
    IqPool::Handle registration{};
    bool detached = false;
    std::optional<IqPool::ConsumerStats> lastWorkerStats;
    WenetPoolBatch copied;
};

Route& route(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed WENET pool route");
    return *reinterpret_cast<Route*>(handle);
}

void capacity(JNIEnv* env, jarray array, jsize minimum) {
    if (!array || env->GetArrayLength(array) < minimum)
        throw std::invalid_argument("WENET pool transfer buffer too small");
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

jlong estimate(double value) {
    return std::isfinite(value) && std::abs(value)<1e12 ? jlong(value) : std::numeric_limits<jlong>::min();
}
void snapshotWorker(Route& r) {
    if (!r.detached)
        if (const auto worker = r.pool.consumerStats(r.registration)) r.lastWorkerStats = worker;
}
}

#define WENET_POOL_JNI(name) Java_dev_carpathian_sdr_WenetPoolNative_##name

extern "C" JNIEXPORT jlong JNICALL WENET_POOL_JNI(attach)(
    JNIEnv* env, jobject, jlong wp1, jint profile, jint rate, jlong center, jdouble offset, jdouble bandwidth, jint queueBlocks) {
    return guarded(env, [&] {
        if(profile < 0 || profile > 3) throw std::invalid_argument("Invalid Wenet profile");
        auto config = balloon::WenetConfig{static_cast<balloon::WenetProfile>(profile), uint32_t(rate), offset, bandwidth};
        auto result = std::make_unique<Route>(Route{
            wp1IqPool(wp1), std::make_shared<WenetPoolConsumer>(config, center, queueBlocks), {}, false, {}, {}});
        const auto attachment = result->pool.attach(result->consumer);
        if (attachment.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("WENET pool attach failed");
        result->registration = attachment.handle;
        return reinterpret_cast<jlong>(result.release());
    });
}

extern "C" JNIEXPORT jint JNICALL WENET_POOL_JNI(read)(
    JNIEnv* env, jobject, jlong handle, jbyteArray packets, jlongArray packetTiming,
    jlongArray timing, jlongArray stats) {
    return guarded(env, [&]() -> jint {
        capacity(env, packets, 1024); capacity(env, packetTiming, 4);
        capacity(env, timing, 14); capacity(env, stats, 10);
        auto& r=route(handle);auto& batch=r.copied;
        if(!r.consumer->read(batch)) return -1;
        const auto& input=batch.input;
        const jlong stamp[]{jlong(batch.epoch),jlong(input.generation),input.centerHz,
            input.sampleRate,jlong(input.first),jlong(input.first+input.count),
            batch.selected,batch.eligibleMask,batch.activeMask,batch.verifiedLock?1:0,
            batch.profiles[0],batch.profiles[1],batch.profiles[2],batch.profiles[3]};
        jlong samples[4]{};
        for(size_t i=0;i<batch.count;i++) {
            env->SetByteArrayRegion(packets,i*256,256,reinterpret_cast<const jbyte*>(batch.packets[i].bytes.data()));
            samples[i]=batch.packets[i].throughSample;
        }
        const auto& m=batch.modem;
        const jlong values[]{jlong(m.packets),jlong(m.crcFailures),jlong(m.fecFailures),jlong(m.parityUnconverged),
            jlong(m.correctedBits),jlong(m.gaps),jlong(m.outputDrops + r.consumer->stats().overflowBlocks),estimate(m.offsetEstimateHz),
            estimate(m.ebNoEstimateDb*100),m.locked?1:0};
        env->SetLongArrayRegion(timing,0,14,stamp);env->SetLongArrayRegion(packetTiming,0,4,samples);
        env->SetLongArrayRegion(stats,0,10,values);
        return env->ExceptionCheck() ? -1 : batch.count;
    });
}

extern "C" JNIEXPORT jboolean JNICALL WENET_POOL_JNI(current)(
    JNIEnv* env, jobject, jlong handle, jlong epoch) {
    return guarded(env, [&] { return route(handle).consumer->current(epoch); });
}

extern "C" JNIEXPORT jlong JNICALL WENET_POOL_JNI(epoch)(JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return jlong(route(handle).consumer->epoch()); });
}

extern "C" JNIEXPORT jboolean JNICALL WENET_POOL_JNI(reached)(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong through) {
    return guarded(env, [&] {
        const auto p = route(handle).consumer->progress();
        return through >= 0 && p && p->generation == uint32_t(generation) &&
               p->through >= uint64_t(through);
    });
}

extern "C" JNIEXPORT void JNICALL WENET_POOL_JNI(stats)(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    guarded(env, [&] {
        capacity(env, output, 9);
        auto& r=route(handle);snapshotWorker(r);const auto s=r.consumer->stats();const auto& w=r.lastWorkerStats;
        const jlong values[]{jlong(s.overflowBlocks),jlong(s.overflowComplex),jlong(s.staleBlocks),
            jlong(s.rejectedBlocks),jlong(s.gaps),jlong(s.knownMissingComplex),
            w ? jlong(w->callbackFailures) : -1, w && w->workerCpuNs ? jlong(*w->workerCpuNs) : -1,
            w ? jlong(w->samples) : -1};
        env->SetLongArrayRegion(output,0,9,values);
        return true;
    });
}

extern "C" JNIEXPORT jboolean JNICALL WENET_POOL_JNI(detach)(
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

extern "C" JNIEXPORT void JNICALL WENET_POOL_JNI(retire)(JNIEnv* env, jobject, jlong handle) {
    guarded(env, [&] { route(handle).consumer->retire(); return true; });
}

extern "C" JNIEXPORT void JNICALL WENET_POOL_JNI(release)(JNIEnv*, jobject, jlong handle) {
    // After a detach timeout the pool still owns the worker's shared reference.
    delete reinterpret_cast<Route*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL WENET_POOL_JNI(waitSignal)(
    JNIEnv* env, jobject, jlong handle) {
    return guarded(env, [&] { return reinterpret_cast<jlong>(&route(handle).consumer->outputSignal()); });
}

extern "C" JNIEXPORT jint JNICALL WENET_POOL_JNI(apiVersion)(JNIEnv*,jobject) {return 2;}
