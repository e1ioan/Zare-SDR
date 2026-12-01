// Host validation bridge only. Android routing and JNI belong to Main.
#include "consumers/acars_consumer.h"
#include "pool/iq_pool.h"
#include "pool/iq_convert.h"
#include <jni.h>
#include <chrono>
#include <thread>
#ifdef WP2_HAS_COMPAT
#include "cu8_adapter.h"
#endif

namespace {
using namespace sdr;
using namespace std::chrono_literals;

struct Session {
    std::shared_ptr<AcarsPoolConsumer> consumer;
    IqPool pool{{32, kMaxIqComplex, 1, 29}};
    IqPool::Handle handle;
    uint64_t pushed = 0;
    std::array<uint8_t, 4 * kMaxIqComplex> input;
    AcarsPoolPcm pcm;
    explicit Session(AcarsPoolPlan plan)
        : consumer(std::make_shared<AcarsPoolConsumer>(std::move(plan), 32)) {
        auto attachment = pool.attach(consumer);
        if (attachment.status != IqPool::AttachStatus::Attached) {
            throw std::runtime_error("Test pool attach failed");
        }
        handle = attachment.handle;
    }
};

void fail(JNIEnv* env, const char* message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}

#ifdef WP2_HAS_COMPAT
struct Compat {
    zare::rsp::Cu8Adapter adapter;
    std::array<uint8_t, 4 * kMaxIqComplex> input;
    std::array<uint8_t, 2 * kMaxIqComplex> output;
};
#endif
}

extern "C" JNIEXPORT jlong JNICALL Java_Wp2Host_open(
    JNIEnv* env, jobject, jlongArray frequencies) {
    try {
        AcarsPoolPlan plan{"host-validation"};
        plan.count = env->GetArrayLength(frequencies);
        if (!plan.count || plan.count > plan.channelsHz.size()) {
            throw std::invalid_argument("Invalid test plan size");
        }
        jlong values[8];
        env->GetLongArrayRegion(frequencies, 0, plan.count, values);
        if (env->ExceptionCheck()) return 0;
        for (uint32_t c = 0; c < plan.count; ++c) plan.channelsHz[c] = values[c];
        return reinterpret_cast<jlong>(new Session(std::move(plan)));
    } catch (const std::exception& e) {
        fail(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_Wp2Host_pushRead(
    JNIEnv* env, jobject, jlong h, jbyteArray input, jint count, jlong first,
    jint rate, jlong center, jint generation, jboolean boundary, jboolean signedInput,
    jobjectArray output, jintArray counts, jlongArray clock) {
    auto& s = *reinterpret_cast<Session*>(h);
    const int bytes = count * (signedInput ? 4 : 2);
    env->GetByteArrayRegion(input, 0, bytes, reinterpret_cast<jbyte*>(s.input.data()));
    if (env->ExceptionCheck()) return false;
    InputMeta meta{uint64_t(first), uint32_t(rate), int64_t(center),
                   uint32_t(generation), bool(boundary)};
    const auto status = signedInput ? s.pool.pushCs16(s.input.data(), bytes, count, meta)
                                    : s.pool.pushCu8(s.input.data(), bytes, count, meta);
    if (status != IqPool::Push::Published) {
        fail(env, "Test pool push failed");
        return false;
    }
    ++s.pushed;
    const auto deadline = std::chrono::steady_clock::now() + 5s;
    while (true) {
        const auto stats = s.pool.consumerStats(s.handle);
        if (stats && stats->blocks == s.pushed) break;
        if (std::chrono::steady_clock::now() >= deadline) {
            fail(env, "Test pool worker timed out");
            return false;
        }
        std::this_thread::yield();
    }
    if (!s.consumer->read(s.pcm)) return false;
    const auto& b = s.pcm;
    jlong values[] = {jlong(b.boundary.epoch), jlong(b.origin), jlong(b.firstPcm),
                      jlong(b.input.first + b.input.count)};
    jint n[8];
    for (uint32_t c = 0; c < s.consumer->plan().count; ++c) {
        auto array = static_cast<jfloatArray>(env->GetObjectArrayElement(output, c));
        env->SetFloatArrayRegion(array, 0, b.count, b.channels[c].data());
        env->DeleteLocalRef(array);
        n[c] = b.count;
    }
    env->SetIntArrayRegion(counts, 0, s.consumer->plan().count, n);
    env->SetLongArrayRegion(clock, 0, 4, values);
    return s.consumer->isCurrent(b.boundary.epoch);
}

extern "C" JNIEXPORT void JNICALL Java_Wp2Host_close(JNIEnv* env, jobject, jlong h) {
    std::unique_ptr<Session> s(reinterpret_cast<Session*>(h));
    s->consumer->retire();
    if (s->pool.detach(s->handle, 5s) != IqPool::Completion::Complete) {
        fail(env, "Test detach failed");
    }
}

#ifdef WP2_HAS_COMPAT
extern "C" JNIEXPORT jlong JNICALL Java_Wp2Host_openCompat(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new Compat);
}
extern "C" JNIEXPORT void JNICALL Java_Wp2Host_closeCompat(JNIEnv*, jobject, jlong h) {
    delete reinterpret_cast<Compat*>(h);
}
extern "C" JNIEXPORT jint JNICALL Java_Wp2Host_convert(
    JNIEnv* env, jobject, jlong h, jbyteArray input, jint count, jlong first,
    jbyteArray output, jlongArray outFirst) {
    auto& s = *reinterpret_cast<Compat*>(h);
    env->GetByteArrayRegion(input, 0, count * 4, reinterpret_cast<jbyte*>(s.input.data()));
    if (env->ExceptionCheck()) return 0;
    uint32_t written = 0;
    jlong index = -1;
    try {
        for (int at = 0; at < count;) {
            const int n = std::min(zare::rsp::Cu8Adapter::maxInputComplex, count - at);
            const auto r = s.adapter.process(s.input.data() + 4 * at, 4 * n, first + at,
                false, s.output.data() + 2 * written, s.output.size() - 2 * written);
            if (index < 0 && r.count) index = r.first;
            written += r.count;
            at += n;
        }
    } catch (const std::exception& e) {
        fail(env, e.what());
        return 0;
    }
    env->SetByteArrayRegion(output, 0, 2 * written, reinterpret_cast<jbyte*>(s.output.data()));
    env->SetLongArrayRegion(outFirst, 0, 1, &index);
    return written;
}
#endif
