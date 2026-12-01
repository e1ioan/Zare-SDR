// SPDX-License-Identifier: GPL-3.0-or-later
#include "../iq_pool/registration_churn.h"
#include <jni.h>
sdr::IqPool& wp1IqPool(jlong);
extern "C" JNIEXPORT jint JNICALL
Java_dev_carpathian_sdr_TestSlots_free(JNIEnv*, jobject, jlong h) {
    return sdr::IqPoolTestAccess::free(wp1IqPool(h));
}
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_carpathian_sdr_TestSlots_churn(JNIEnv*, jobject, jlong h) {
    return registration_test::churn(wp1IqPool(h), 80);
}
