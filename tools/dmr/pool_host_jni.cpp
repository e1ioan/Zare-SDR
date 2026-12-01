// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only acquisition shim. The pool, route and decoder JNI are production code.
#include "pool/iq_pool.h"
#include <array>
#include <jni.h>

sdr::IqPool& wp1PoolForDmr(jlong h) { return *reinterpret_cast<sdr::IqPool*>(h); }

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_DmrPoolBridgeCheck_create(
    JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new sdr::IqPool());
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_DmrPoolBridgeCheck_push(
    JNIEnv* e, jobject, jlong h, jbyteArray iq, jlong first, jint generation, jboolean gap,
    jint rate, jlong center) {
    std::array<uint8_t, 32768> bytes;
    const auto n = e->GetArrayLength(iq);
    if (n <= 0 || n % 2 || size_t(n) > bytes.size()) return false;
    e->GetByteArrayRegion(iq, 0, n, reinterpret_cast<jbyte*>(bytes.data()));
    if (e->ExceptionCheck()) return false;
    return wp1PoolForDmr(h).pushCu8(bytes.data(), n, n / 2,
        {uint64_t(first), uint32_t(rate), center, uint32_t(generation), bool(gap)}) ==
        sdr::IqPool::Push::Published;
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_DmrPoolBridgeCheck_destroy(
    JNIEnv*, jobject, jlong h) {
    delete reinterpret_cast<sdr::IqPool*>(h);
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_DmrPoolBridgeCheck_pushCs16(
    JNIEnv* e, jobject, jlong h, jbyteArray iq, jlong first, jint generation, jboolean gap,
    jint rate, jlong center) {
    std::array<uint8_t,65536> bytes;
    const auto n=e->GetArrayLength(iq);
    if(n<=0 || n%4 || size_t(n)>bytes.size())return false;
    e->GetByteArrayRegion(iq,0,n,reinterpret_cast<jbyte*>(bytes.data()));
    if(e->ExceptionCheck())return false;
    return wp1PoolForDmr(h).pushCs16(bytes.data(),n,n/4,
        {uint64_t(first),uint32_t(rate),center,uint32_t(generation),bool(gap)})==sdr::IqPool::Push::Published;
}
