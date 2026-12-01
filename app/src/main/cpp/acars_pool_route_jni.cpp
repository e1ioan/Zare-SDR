#include "consumers/acars_consumer.h"
#include "pool/iq_pool.h"

#include <jni.h>
#include <chrono>
#include <memory>
#include <stdexcept>

sdr::IqPool& wp1PoolForAcars(jlong handle);
uint32_t wp1AcarsQueueBlocks(jlong handle);

uint32_t wp1SourceRate(jlong handle);
namespace {
using namespace sdr;
using namespace std::chrono_literals;

struct Route {
    IqPool& pool;
    std::shared_ptr<AcarsPoolConsumer> consumer;
    IqPool::Handle registration{};
    bool detached = false;
    AcarsPoolPcm batch;
};

Route& route(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed ACARS pool route");
    return *reinterpret_cast<Route*>(handle);
}

void fail(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

void capacity(JNIEnv* env, jarray buffer, jsize size) {
    if (!buffer || env->GetArrayLength(buffer) < size)
        throw std::invalid_argument("ACARS pool transfer buffer too small");
}
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_attach(
    JNIEnv* env, jobject, jlong wp1, jstring id, jlongArray frequencies) {
    try {
        if (!id || !frequencies) throw std::invalid_argument("Missing ACARS pool plan");
        const auto count = env->GetArrayLength(frequencies);
        if (count < 1 || count > int(acars_detail::kMaxChannels))
            throw std::invalid_argument("Invalid ACARS pool channel count");
        AcarsPoolPlan plan;
        plan.count = count;
        const char* chars = env->GetStringUTFChars(id, nullptr);
        if (!chars) return 0;
        try {
            plan.id = chars;
        } catch (...) {
            env->ReleaseStringUTFChars(id, chars);
            throw;
        }
        env->ReleaseStringUTFChars(id, chars);
        std::array<jlong, acars_detail::kMaxChannels> channels{};
        env->GetLongArrayRegion(frequencies, 0, count, channels.data());
        if (env->ExceptionCheck()) return 0;
        for (int i = 0; i < count; ++i) plan.channelsHz[i] = channels[i];
        auto& pool = wp1PoolForAcars(wp1);
        auto result = std::make_unique<Route>(Route{
            pool, std::make_shared<AcarsPoolConsumer>(std::move(plan), wp1AcarsQueueBlocks(wp1), wp1SourceRate(wp1)), {}, false, {}});
        const auto attachment = pool.attach(result->consumer);
        if (attachment.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("ACARS pool attach failed");
        result->registration = attachment.handle;
        return reinterpret_cast<jlong>(result.release());
    } catch (const std::exception& e) {
        fail(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_read(
    JNIEnv* env, jobject, jlong handle, jobjectArray pcm, jlongArray timing) {
    try {
        auto& r = route(handle);
        const auto channels = r.consumer->plan().count;
        capacity(env, pcm, channels);
        capacity(env, timing, 7);
        if (!r.consumer->read(r.batch)) return 0;
        const auto& b = r.batch;
        for (uint32_t c = 0; c < channels; ++c) {
            const auto output = static_cast<jfloatArray>(env->GetObjectArrayElement(pcm, c));
            if (env->ExceptionCheck()) return 0;
            capacity(env, output, b.count);
            env->SetFloatArrayRegion(output, 0, b.count, b.channels[c].data());
            env->DeleteLocalRef(output);
            if (env->ExceptionCheck()) return 0;
        }
        const jlong stamp[]{jlong(b.boundary.epoch), jlong(b.input.generation), b.input.centerHz,
                            jlong(b.input.sampleRate), jlong(b.origin), jlong(b.firstPcm),
                            jlong(b.input.first + b.input.count)};
        env->SetLongArrayRegion(timing, 0, 7, stamp);
        return env->ExceptionCheck() ? 0 : b.count;
    } catch (const std::exception& e) {
        fail(env, e);
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_current(
    JNIEnv* env, jobject, jlong handle, jlong epoch) {
    try {
        return route(handle).consumer->isCurrent(epoch);
    } catch (const std::exception& e) {
        fail(env, e);
        return false;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_reached(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong through) {
    try {
        const auto progress = route(handle).consumer->progress();
        return progress && progress->generation == uint32_t(generation) &&
               progress->sourceThrough >= uint64_t(through);
    } catch (const std::exception& e) {
        fail(env, e);
        return false;
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_stats(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    try {
        capacity(env, output, 10);
        auto& r = route(handle);
        const auto s = r.consumer->stats();
        const auto worker = r.detached ? std::nullopt : r.pool.consumerStats(r.registration);
        const jlong values[]{jlong(s.publishedBatches), jlong(s.publishedPcmPerChannel),
            jlong(s.outputDroppedBlocks), jlong(s.outputDroppedComplex), jlong(s.staleBatches),
            jlong(s.rejectedInputBlocks), jlong(s.poolSkippedBlocks), jlong(s.gaps),
            jlong(s.unlocatedGaps), worker ? jlong(worker->callbackFailures) : -1,
            worker && worker->workerCpuNs ? jlong(*worker->workerCpuNs) : -1};
        env->SetLongArrayRegion(output, 0, std::min<jsize>(env->GetArrayLength(output), 11), values);
    } catch (const std::exception& e) {
        fail(env, e);
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_detach(
    JNIEnv* env, jobject, jlong handle) {
    try {
        auto& r = route(handle);
        if (!r.detached)
            r.detached = r.pool.detach(r.registration, 250ms) == IqPool::Completion::Complete;
        return r.detached;
    } catch (const std::exception& e) {
        fail(env, e);
        return false;
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_retire(
    JNIEnv* env, jobject, jlong handle) {
    try {
        route(handle).consumer->retire();
    } catch (const std::exception& e) {
        fail(env, e);
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_release(
    JNIEnv*, jobject, jlong handle) {
    // On a detach timeout, the pool still owns its worker's shared pointer.
    delete reinterpret_cast<Route*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_AcarsPoolRoute_00024Jni_waitSignal(
    JNIEnv* env, jobject, jlong handle) {
    try {
        return reinterpret_cast<jlong>(&route(handle).consumer->outputSignal());
    } catch (const std::exception& e) { fail(env, e); return 0; }
}
