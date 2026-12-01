// SPDX-License-Identifier: GPL-3.0-or-later
#include "pool/iq_pool.h"

#include <chrono>
#include <jni.h>
#include <stdexcept>

sdr::IqPool &wp1IqPool(jlong handle);

namespace {
using namespace sdr;
struct Route {
  IqPool &pool;
  std::shared_ptr<BoundConsumer> consumer;
  IqPool::Handle registration{};
  bool detached = false;
};

Route &route(jlong handle) {
  if (!handle)
    throw std::invalid_argument("Closed Digital voice pool route");
  return *reinterpret_cast<Route *>(handle);
}

void capacity(JNIEnv *env, jarray array, jsize count) {
  if (!array || env->GetArrayLength(array) < count)
    throw std::invalid_argument("Digital voice pool transfer buffer too small");
}

template <class Fn> auto guarded(JNIEnv *env, Fn fn) -> decltype(fn()) {
  try {
    return fn();
  } catch (const std::exception &error) {
    if (!env->ExceptionCheck())
      env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),
                    error.what());
    return {};
  }
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL FRAMED_JNI(attach)(JNIEnv *env, jobject,
                                                      jlong wp1, jint rate,
                                                      jlong center, jint offset,
                                                      jint queueBlocks) {
  return guarded(env, [&] {
    auto &pool = wp1IqPool(wp1);
    auto result = std::make_unique<Route>(
        Route{pool, std::make_shared<BoundConsumer>(rate, center, offset,
                                                    queueBlocks)});
    const auto attachment = pool.attach(result->consumer);
    if (attachment.status != IqPool::AttachStatus::Attached)
      throw std::runtime_error("Digital voice pool attach failed");
    result->registration = attachment.handle;
    return reinterpret_cast<jlong>(result.release());
  });
}

extern "C" JNIEXPORT jboolean JNICALL FRAMED_JNI(current)(JNIEnv *env, jobject,
                                                          jlong handle,
                                                          jlong epoch) {
  return guarded(env, [&] { return route(handle).consumer->current(epoch); });
}

extern "C" JNIEXPORT jlong JNICALL FRAMED_JNI(epoch)(JNIEnv *env, jobject,
                                                     jlong handle) {
  return guarded(env, [&] { return jlong(route(handle).consumer->epoch()); });
}

extern "C" JNIEXPORT jboolean JNICALL FRAMED_JNI(reached)(JNIEnv *env, jobject,
                                                          jlong handle,
                                                          jint generation,
                                                          jlong through) {
  return guarded(env, [&] {
    return through >= 0 && route(handle).consumer->reached(generation, through);
  });
}

extern "C" JNIEXPORT jboolean JNICALL FRAMED_JNI(stats)(JNIEnv *env, jobject,
                                                        jlong handle,
                                                        jlongArray output) {
  return guarded(env, [&] {
    capacity(env, output, 3);
    auto &r = route(handle);
    const auto worker =
        r.detached ? std::nullopt : r.pool.consumerStats(r.registration);
    const jlong values[] = {
        jlong(r.consumer->drops.load()), jlong(r.consumer->skips()),
        worker && worker->workerCpuNs ? jlong(*worker->workerCpuNs) : -1};
    env->SetLongArrayRegion(output, 0, 3, values);
    return !env->ExceptionCheck();
  });
}

extern "C" JNIEXPORT jboolean JNICALL FRAMED_JNI(detach)(JNIEnv *env, jobject,
                                                         jlong handle) {
  return guarded(env, [&] {
    auto &r = route(handle);
    if (!r.detached)
      r.detached =
          r.pool.detach(r.registration, std::chrono::milliseconds(250)) ==
          IqPool::Completion::Complete;
    return r.detached;
  });
}

extern "C" JNIEXPORT jboolean JNICALL FRAMED_JNI(retire)(JNIEnv *env, jobject,
                                                         jlong handle) {
  return guarded(env, [&] {
    route(handle).consumer->retire();
    return true;
  });
}

extern "C" JNIEXPORT void JNICALL FRAMED_JNI(release)(JNIEnv *, jobject,
                                                      jlong handle) {
  // If detach timed out, the pool still owns the callback and its buffers.
  delete reinterpret_cast<Route *>(handle);
}

extern "C" JNIEXPORT jlong JNICALL FRAMED_JNI(waitSignal)(JNIEnv *env, jobject,
                                                          jlong handle) {
  return guarded(env, [&] {
    return reinterpret_cast<jlong>(&route(handle).consumer->signal);
  });
}
