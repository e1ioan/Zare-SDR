// SPDX-License-Identifier: GPL-3.0-or-later
// Host test seam for CF32, which WP1 reserves as a tag but does not ingest.
#include "../../app/src/main/cpp/consumers/adsb_pool_consumer.h"
#include <jni.h>
#include <vector>

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_AdsbCf32Probe_magnitudes(
    JNIEnv* env, jobject, jfloatArray iq, jint rate, jdoubleArray out) {
    const auto length = env->GetArrayLength(iq);
    const auto count = length / 2;
    if (length % 2 || count < 1 || count > static_cast<jint>(sdr::kMaxIqComplex) ||
        env->GetArrayLength(out) < count || (rate != 2000000 && rate != 2048000))
        return -1;
    std::vector<jfloat> interleaved(length);
    env->GetFloatArrayRegion(iq, 0, length, interleaved.data());
    if (env->ExceptionCheck()) return -1;
    std::vector<sdr::cf32> samples(count);
    for (int n = 0; n < count; ++n) samples[n] = {interleaved[2*n], interleaved[2*n + 1]};
    sdr::AdsbPoolConsumer consumer(rate, 1090000000, 4);
    sdr::BlockMeta meta{};
    meta.sampleRate = rate;
    meta.centerHz = 1090000000;
    meta.count = count;
    meta.sourceFormat = sdr::IqFormat::CF32_LE;
    consumer.reconfigure(meta);
    consumer.process(samples.data(), meta);
    sdr::AdsbPoolBatch batch;
    if (!consumer.read(batch) || batch.input.count != meta.count ||
        batch.input.sourceFormat != sdr::IqFormat::CF32_LE || !consumer.current(batch.epoch))
        return -1;
    env->SetDoubleArrayRegion(out, 0, count, batch.magnitudes.data());
    return count;
}
