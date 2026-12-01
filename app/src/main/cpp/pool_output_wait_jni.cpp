#include <jni.h>
#include "consumers/output_signal.h"

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_PoolOutputWait_sequence(
    JNIEnv*, jobject, jlong handle) {
    return reinterpret_cast<sdr::OutputSignal*>(handle)->sequence();
}

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_PoolOutputWait_waitForChange(
    JNIEnv*, jobject, jlong handle, jlong sequence, jint timeoutMs) {
    return reinterpret_cast<sdr::OutputSignal*>(handle)->wait(uint32_t(sequence), timeoutMs);
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_PoolOutputWait_wake(
    JNIEnv*, jobject, jlong handle) {
    reinterpret_cast<sdr::OutputSignal*>(handle)->notify();
}
