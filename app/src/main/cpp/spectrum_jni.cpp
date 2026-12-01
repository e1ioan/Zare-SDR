#include <jni.h>
#include "spectrum.h"
extern "C" JNIEXPORT jdouble JNICALL
Java_dev_carpathian_sdr_NativeSpectrum_compute(JNIEnv* env, jobject, jbyteArray input, jfloatArray output) {
    const int size = input ? env->GetArrayLength(input) : 0;
    if (size < 2*sdr::FFT_SIZE || size > 2*sdr::SPECTRUM_MAX_COMPLEX || size % 2 ||
        !output || env->GetArrayLength(output) != sdr::FFT_SIZE) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),
            "Spectrum needs 2048..32768 complete CU8 complex samples and 2048 output bins");
        return 0;
    }
    std::array<uint8_t, 2*sdr::SPECTRUM_MAX_COMPLEX> iq{};
    std::array<float, sdr::FFT_SIZE> bins{};
    env->GetByteArrayRegion(input, 0, size, reinterpret_cast<jbyte*>(iq.data()));
    if (env->ExceptionCheck()) return 0;
    const double effectiveAverages = sdr::welchSpectrum(iq.data(), size/2, bins.data());
    env->SetFloatArrayRegion(output, 0, bins.size(), bins.data());
    return effectiveAverages;
}
