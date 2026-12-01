// SPDX-License-Identifier: GPL-3.0-or-later
// Includes BSD-3-Clause sampling-phase recovery. See licenses/ADSB_PHASE_LICENSE.txt.
#include "consumers/adsb_magnitude.h"
#include "consumers/adsb_interpolation.h"
#include "pool/iq_convert.h"
#include <jni.h>
#include <limits>
#include <array>
#include <cmath>
#include <algorithm>
#include <cstdint>

namespace {
struct Detector {
    std::array<double,1024> magnitude{};
    sdr::adsb_detail::Magnitude magnitudeConverter;
    int64_t cursor,end,candidates=0;
    const int64_t first;
    const sdr::adsb_detail::WideGrid grid;
    const int64_t sourceOrigin; // wide scanner uses a local clock; -1 denotes identity
    bool atEof = false;
    double noiseMagnitude = 1e-5;
    double acceptedEnd=-1,scale,halfWindow,bitWindow;
    int longLookahead,shortLookahead;
    const sdr::adsb_detail::Interpolation& interpolation;
    jmethodID accept;
    Detector(int rate, int64_t origin, int64_t scannerFirst, bool converted, jmethodID callback)
        : magnitudeConverter(sdr::adsb_detail::scannerRate(rate)),
          cursor(scannerFirst), end(cursor), first(cursor),
          grid(rate), sourceOrigin(converted ? origin : -1),
          scale(sdr::adsb_detail::scannerRate(rate) / 1e6), halfWindow(.5*scale), bitWindow(.35*scale),
          longLookahead(static_cast<int>(std::ceil(121*scale))), shortLookahead(static_cast<int>(std::ceil(64*scale))),
          interpolation(interpolationPlan()), accept(callback) {}
    static const sdr::adsb_detail::Interpolation& interpolationPlan() {
        static const sdr::adsb_detail::Interpolation plan;
        return plan;
    }
    double at(int64_t index)const{return magnitude[static_cast<uint64_t>(index)&1023];}
    double average(double start,double duration)const {
        double stop=start+duration,sum=0;
        int64_t i=static_cast<int64_t>(std::floor(start));
        while(i<stop) {sum+=at(i)*(std::min(stop,i+1.0)-std::max(start,static_cast<double>(i)));i++;}
        return sum/duration;
    }
    // Adapt the shared normalized input. Clamp the estimator's input so brief
    // aircraft bursts cannot set the long-term background level.
    double thresholdUnit() const {
        return std::min(sdr::adsb_detail::kMaximumThresholdUnit, std::max(1e-6, noiseMagnitude * 0.5));
    }

    // The first phase that slices valid bytes can lead the burst by a source sample.
    // At the wide EOF fence this difference determines whether the last bit was fully
    // observed. Estimate its timing from the PPM half-cell contrast of those
    // same bytes. The fit excludes the final 12 bits, which may use the shortened
    // FIR support at the edge of the recording (48 source samples = 9.375 us).
    double wideEndPhase(const std::array<uint8_t,14>& bytes, int length, double start) const {
        double bestStart = start, bestScore = -std::numeric_limits<double>::infinity();
        for (int phase = -24; phase <= 24; ++phase) {
            const double trial = start + phase / 16.0;
            if (trial < first) continue;
            double score = 0;
            for (int bit = 0; bit < length - 12; ++bit) {
                const double left = trial + (8 + bit) * scale;
                const double contrast = average(left, halfWindow) - average(left + halfWindow, halfWindow);
                score += (bytes[bit / 8] & (0x80 >> (bit % 8))) ? contrast : -contrast;
            }
            if (score > bestScore) {
                bestScore = score;
                bestStart = trial;
            }
        }
        return bestStart;
    }

    bool publish(JNIEnv* env, jobject owner, const std::array<uint8_t,14>& bytes,
                 int length, double start, bool& accepted) {
        auto payload = env->NewByteArray(length / 8);
        if (!payload) return false;
        env->SetByteArrayRegion(payload, 0, length / 8,
                               reinterpret_cast<const jbyte*>(bytes.data()));
        if (env->ExceptionCheck()) { env->DeleteLocalRef(payload); return false; }
        auto preamble = static_cast<int64_t>(std::floor(start));
        auto observed = static_cast<int64_t>(std::ceil(start + (8 + length) * scale)) - 1;
        if (sourceOrigin >= 0) {
            // Map fractional scanner ticks to source samples. Round before adding
            // the 64-bit segment origin, only at the public sample boundary.
            const double timedStart = atEof && end - (start + (8 + length) * scale) <= 3
                ? wideEndPhase(bytes, length, start) : start;
            const auto sixteenths = static_cast<int64_t>(timedStart * 16);
            preamble = sourceOrigin + grid.preamble(sixteenths);
            observed = sourceOrigin + grid.lastSample(sixteenths, 8 + length);
        }
        const auto result = env->CallBooleanMethod(owner, accept, payload,
            static_cast<jlong>(preamble), static_cast<jlong>(observed));
        env->DeleteLocalRef(payload);
        if (env->ExceptionCheck()) return false;
        if (result) {
            acceptedEnd = start + (8 + length) * scale;
            accepted = true;
        }
        return true;
    }

    // Sampling-phase recovery derived from the BSD-3-Clause dump1090 phase
    // enhancement algorithm (Oliver Jowett). See licenses/ADSB_PHASE_LICENSE.txt.
    // Work on owned half-microsecond cells. Never change the magnitude ring,
    // infer a CRC bit, or commit a cursor advance before the Kotlin parser accepts.
    bool recover(JNIEnv* env, jobject owner, bool& accepted) {
        const double unit = thresholdUnit();
        for (int phase = 0; phase < 8; ++phase) {
            const double start = cursor + phase * 0.125;
            if (start < acceptedEnd || end < start + 64 * scale) continue;
            std::array<double,240> cells{};
            const int available = std::min(240, static_cast<int>(std::floor((end - start) / halfWindow)));
            for (int n = 0; n < 16; ++n)
                cells[n] = average(start + n * halfWindow, halfWindow);
            if (!(cells[0] > cells[1] && cells[1] < cells[2] && cells[2] > cells[3] &&
                  cells[3] < cells[0] && cells[4] < cells[0] && cells[5] < cells[0] &&
                  cells[6] < cells[0] && cells[7] > cells[8] && cells[8] < cells[9] &&
                  cells[9] > cells[6])) continue;
            const double high = (cells[0] + cells[2] + cells[7] + cells[9]) / 4;
            const double low = (cells[4] + cells[5] + cells[11] + cells[12] + cells[13] + cells[14]) / 6;
            if (high < 6 * unit || high < 1.5 * low + 2 * unit) continue;
            if (std::max({cells[4], cells[5], cells[11], cells[12], cells[13], cells[14]}) >= high * 2 / 3)
                continue;

            for (int n = 16; n < available; ++n)
                cells[n] = average(start + n * halfWindow, halfWindow);
            const double previous = start - halfWindow >= first ? average(start - halfWindow, halfWindow) : 0;
            const double onTime = cells[0] + cells[2] + cells[7] + cells[9];
            const double early = 2 * (previous + cells[6]);
            const double late = 2 * (cells[3] + cells[10]);
            const double leakage = std::max(early, late);
            const double correction = leakage / (leakage + onTime);
            const double up = 1 + correction, down = 1 - correction;
            const bool backwards = early > late;
            // Forward recovery can change the leading DF bit. Correct it before
            // deciding the frame length, including for a short frame at EOF.
            if (!backwards) cells[16] *= up;
            const int length = cells[16] > cells[17] ? 112 : 56;
            const int stop = 16 + 2 * length;
            if (available < stop) continue;
            if (backwards) {
                cells[stop - 1] *= up;
                for (int n = stop - 2; n > 16; n -= 2)
                    cells[n - 1] *= cells[n] > cells[n + 1] ? down : up;
            } else {
                for (int n = 16; n < stop - 2; n += 2)
                    cells[n + 2] *= cells[n] > cells[n + 1] ? up : down;
            }
            std::array<uint8_t,14> bytes{};
            double contrast = 0;
            bool tied = false;
            for (int bit = 0; bit < length; ++bit) {
                const double a = cells[16 + 2 * bit], b = cells[17 + 2 * bit];
                contrast += std::abs(a - b);
                tied |= a == b;
                if (a > b) bytes[bit / 8] |= 128 >> (bit % 8);
            }
            if (tied || ((bytes[0] & 128) ? 112 : 56) != length || contrast / length < 2 * unit)
                continue;
            ++candidates;
            if (!publish(env, owner, bytes, length, start, accepted)) return false;
            if (accepted) return true;
        }
        return true;
    }

    // Last resort for smeared pulses: interpolate the sampled envelope before
    // making PPM decisions. This reconstructs measured samples; it never flips
    // bits based on CRC. The same parser must accept every complete hypothesis.
    bool recoverInterpolated(JNIEnv* env, jobject owner, bool& accepted) {
        const double unit=thresholdUnit();
        const int64_t anchor=cursor-6;
        for(int phase=0;phase<8;++phase) {
            const double offset=phase*.125;
            const double start=anchor+offset;
            if(start<acceptedEnd)continue;
            auto avg=[&](double us){return average(start+us*scale,halfWindow);};
            const std::array<double,4> peaks{{avg(0),avg(1),avg(3.5),avg(4.5)}};
            const std::array<double,6> quiet{{avg(2),avg(2.5),avg(5.5),avg(6),avg(6.5),avg(7)}};
            double high=0,low=0;
            for(auto value:peaks)high+=value/4;
            for(auto value:quiet)low+=value/6;
            // Unlike the capped threshold unit, this is an amplitude-independent
            // SNR gate. Continuous broadband noise must not trigger the costly bank.
            if(high<3*noiseMagnitude || high<6*unit || high<2*low+2*unit ||
                *std::min_element(peaks.begin(),peaks.end())<1.3*low+unit ||
                *std::max_element(quiet.begin(),quiet.end())>=high*.75)continue;
            std::array<double,240> cells{};
            int available=0;
            for(int n=0;n<240;++n) {
                const double position=offset+(n+.5)*halfWindow;
                const auto whole=static_cast<int64_t>(std::floor(position));
                const int64_t index=anchor+whole;
                if(index-5<first || index+6>=end)break;
                cells[n]=interpolation.sample(index,position-whole,[&](int64_t i){return at(i);});
                ++available;
            }
            for(int strength=0;strength<=4;++strength)for(int direction=0;direction<2;++direction) {
                if(strength==0 && direction==1)continue;
                auto corrected=cells;
                const double amount=strength*.125,up=1+amount,down=1-amount;
                if(direction==0)corrected[16]*=up;
                const int length=corrected[16]>corrected[17]?112:56;
                const int stop=16+2*length;
                if(available<stop)continue;
                if(direction==1) {
                    corrected[stop-1]*=up;
                    for(int n=stop-2;n>16;n-=2)
                        corrected[n-1]*=corrected[n]>corrected[n+1]?down:up;
                } else {
                    for(int n=16;n<stop-2;n+=2)
                        corrected[n+2]*=corrected[n]>corrected[n+1]?up:down;
                }
                std::array<uint8_t,14> bytes{};
                double contrast=0;bool tied=false;
                for(int bit=0;bit<length;++bit) {
                    const double a=corrected[16+2*bit],b=corrected[17+2*bit];
                    contrast+=std::abs(a-b);tied|=a==b;
                    if(a>b)bytes[bit/8]|=128>>(bit%8);
                }
                const int df=bytes[0]>>3;
                // DF11 interrogator parity is ambiguous under extra hypotheses.
                // Retain its existing acquisition path and validation policy.
                if(tied || ((bytes[0]&128)?112:56)!=length || contrast/length<2*unit ||
                    !(df==0 || df==4 || df==5 || df==16 || df==17 || df==20 || df==21))continue;
                ++candidates;
                if(!publish(env,owner,bytes,length,start,accepted))return false;
                if(accepted)return true;
            }
        }
        return true;
    }

    // Callback is the original Kotlin ModeSParser. Its result determines phase
    // continuation and accepted-frame skipping immediately, just as in portable.
    bool scan(JNIEnv* env,jobject owner,bool eof) {
        const int minimum=eof?shortLookahead:longLookahead;
        while(end-cursor>=minimum) {
            bool accepted=false;
            const double unit = thresholdUnit();
            double peak=std::max(at(cursor),at(cursor+1));
            double floorMagnitude=(at(cursor+4)+at(cursor+5)+at(cursor+12)+at(cursor+13))/4;
            if(static_cast<double>(cursor)>=acceptedEnd && peak>floorMagnitude*1.6+2*unit)for(int phase=0;phase<8;phase++) {
                double start=cursor+phase*.125;
                if(end<start+64*scale)continue;
                auto avg=[&](double us){return average(start+us*scale,halfWindow);};
                double h0=avg(0),h1=avg(1),h35=avg(3.5),h45=avg(4.5);
                double h=(h0+h1+h35+h45)/4;
                if(h<6*unit)continue;
                double low=(avg(2)+avg(2.5)+avg(5.5)+avg(6)+avg(6.5)+avg(7))/6;
                if(h<low*2.0+2*unit)continue;
                if(std::min(std::min(h0,h1),std::min(h35,h45))<low*1.3+unit)continue;
                candidates++;
                std::array<uint8_t,14> bytes{};
                int length=112;bool valid=true;
                for(int bit=0;bit<112;bit++) {
                    if(bit==5) {
                        length=(bytes[0]&128)?112:56;
                        if(end<start+(8+length)*scale){valid=false;break;}
                    }
                    if(bit==length)break;
                    double a=average(start+(8.075+bit)*scale,bitWindow);
                    double b=average(start+(8.575+bit)*scale,bitWindow);
                    if(a==b){valid=false;break;}
                    if(a>b)bytes[bit/8]|=128>>(bit%8);
                }
                if(!valid)continue;
                if (!publish(env, owner, bytes, length, start, accepted)) return false;
                if (accepted) break;
            }
            if (!accepted && static_cast<double>(cursor) >= acceptedEnd &&
                peak > floorMagnitude * 1.6 + 2 * unit)
                if (!recover(env, owner, accepted)) return false;
            // Give ordinary acquisition first refusal across the interpolation
            // support. Delaying the retry also supplies its six future samples.
            const int64_t retry=cursor-6;
            if (!accepted && retry>=first && static_cast<double>(retry)>=acceptedEnd) {
                const double retryPeak=std::max(at(retry),at(retry+1));
                const double retryFloor=(at(retry+4)+at(retry+5)+at(retry+12)+at(retry+13))/4;
                if(retryPeak>2*noiseMagnitude && retryPeak>retryFloor*1.6+2*unit)
                    if(!recoverInterpolated(env,owner,accepted))return false;
            }
            cursor++;
            if(accepted)cursor=std::max(cursor,static_cast<int64_t>(std::floor(acceptedEnd)));
        }
        return true;
    }
    bool push(JNIEnv* env, jobject owner, double value) {
        const double limited = std::min(value, 4 * noiseMagnitude + 1e-6);
        noiseMagnitude += (limited - noiseMagnitude) / (scale * 10000);
        magnitude[static_cast<uint64_t>(end)&1023] = value;
        end++;
        return end-cursor < longLookahead || scan(env, owner, false);
    }

};
void invalid(JNIEnv* env){env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid native ADS-B input");}

Detector* createDetector(JNIEnv* env, jobject owner, jint rate, jlong first, jlong scannerFirst, jlong center) {
    if (!sdr::adsb_detail::fits(rate, center) || first < 0 || first > (1LL << 50) ||
        scannerFirst < 0 || scannerFirst > (1LL << 50) ||
        (!sdr::adsb_detail::converted(rate, center) && scannerFirst != first)) {
        invalid(env);
        return nullptr;
    }
    jclass cls = env->GetObjectClass(owner);
    if (!cls) return nullptr;
    const auto accept = env->GetMethodID(cls, "accept", "([BJJ)Z");
    env->DeleteLocalRef(cls);
    if (!accept) return nullptr;
    try { return new Detector(rate, first, scannerFirst, sdr::adsb_detail::converted(rate, center), accept); }
    catch (...) { return nullptr; }
}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_adsb_NativeAdsbFrontend_create(
    JNIEnv* env, jobject owner, jint rate, jlong first, jlong scannerFirst, jlong center) {
    return reinterpret_cast<jlong>(createDetector(env, owner, rate, first, scannerFirst, center));
}

// The v4 raw-CU8 adapter uses the same input converter and DC/magnitude stage as
// the pool, followed by the same normalized scanner. No legacy LUT is retained.
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_adsb_NativeAdsbFrontend_processNative(
    JNIEnv* env, jobject owner, jlong handle, jbyteArray iq, jint count) {
    auto* state = reinterpret_cast<Detector*>(handle);
    if (!state || state->sourceOrigin >= 0 || !iq || count < 1 || count > 32768 || env->GetArrayLength(iq) < 2 * count ||
        state->end > (1LL << 50) - count) { invalid(env); return 0; }
    std::array<jbyte, 2048> bytes;
    std::array<sdr::cf32, 1024> normalized;
    const auto before = state->candidates;
    for (int first = 0; first < count;) {
        const int size = std::min(count - first, 1024);
        env->GetByteArrayRegion(iq, first * 2, size * 2, bytes.data());
        if (env->ExceptionCheck()) return 0;
        sdr::convertCu8(reinterpret_cast<const uint8_t*>(bytes.data()), size * 2, size,
                        normalized.data(), normalized.size());
        for (int n = 0; n < size; ++n)
            if (!state->push(env, owner, state->magnitudeConverter.process(normalized[n]))) return 0;
        first += size;
    }
    return state->candidates - before;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_carpathian_sdr_core_decoders_adsb_NativeAdsbFrontend_processMagnitudeNative(
    JNIEnv* env, jobject owner, jlong handle, jdoubleArray magnitudes, jint count) {
    auto* state = reinterpret_cast<Detector*>(handle);
    if (!state || !magnitudes || count < 1 || count > 16384 ||
        env->GetArrayLength(magnitudes) < count || state->end > (1LL << 50) - count) {
        invalid(env);
        return 0;
    }
    std::array<jdouble, 1024> copy;
    const auto before = state->candidates;
    for (int first = 0; first < count;) {
        const auto size = std::min(count - first, static_cast<int>(copy.size()));
        env->GetDoubleArrayRegion(magnitudes, first, size, copy.data());
        if (env->ExceptionCheck()) return 0;
        for (int i = 0; i < size; ++i)
            if (!state->push(env, owner, copy[i])) return 0;
        first += size;
    }
    return state->candidates - before;
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_adsb_NativeAdsbFrontend_finishNative(JNIEnv* env,jobject owner,jlong handle) {
    auto* state=reinterpret_cast<Detector*>(handle);if(!state){invalid(env);return 0;}
    int64_t before=state->candidates;
    state->atEof = true;
    state->scan(env,owner,true);return state->candidates-before;
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_adsb_NativeAdsbFrontend_destroy(JNIEnv*,jobject,jlong handle){delete reinterpret_cast<Detector*>(handle);}
