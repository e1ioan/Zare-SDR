// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../../../native/ysf/speech.h"
#include <jni.h>

extern "C" JNIEXPORT jint JNICALL
Java_dev_carpathian_sdr_YsfRecovery_read(JNIEnv* env, jobject, jint dt, jboolean sub,
    jbyteArray payload, jlong token, jlong ordinal, jlongArray fields, jbyteArray bits) {
    if (!payload || !fields || !bits || env->GetArrayLength(payload)!=90 ||
        env->GetArrayLength(fields)<35 || env->GetArrayLength(bits)<55 ||
        (dt!=0 && dt!=2 && dt!=3) || (sub && dt!=3) || token<=0 || ordinal<0) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid YSF recovery frame");
        return 0;
    }
    ysf::Fields f{{0x40,static_cast<uint8_t>(sub?1:0),static_cast<uint8_t>(dt),0}};
    std::array<uint8_t,90> air{};
    env->GetByteArrayRegion(payload,0,90,reinterpret_cast<jbyte*>(air.data()));
    std::array<zare::speech::Unit,5> units{};
    auto count=ysf::recoverSpeech(f,air,token,ordinal,units);
    for (unsigned i=0;i<count;++i) {
        const auto& u=units[i];
        jlong row[7]={2,jlong(u.profile),jlong(u.token),jlong(u.ordinal),u.quality.first,
                      u.quality.total,u.quality.erasure};
        env->SetLongArrayRegion(fields,i*7,7,row);
        env->SetByteArrayRegion(bits,i*11,11,reinterpret_cast<const jbyte*>(u.bits.data()));
    }
    return count;
}
