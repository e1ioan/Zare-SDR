// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <array>
#include <memory>
#include <stdexcept>
#include "dmr_iq.h"
namespace {
struct Stream {
    zare::DmrIqEngine engine;
    std::array<uint8_t,32768> iq{};
    std::deque<zare::DmrIqAudio> out;
    std::deque<zare::DmrIqCallEvent> events;
    // Worker owned; one drain is at most the native IQ capacity (32).
    std::deque<zare::DmrIqDataEvent> data,review;
    uint64_t dataDiscarded=0;
    void collectAudio(uint64_t ticket) {
        retireData();
        auto frames = engine.drain(ticket);
        out.clear();
        for (auto& frame : frames) out.push_back(std::move(frame));
    }
    void clearData() {review.clear();dataDiscarded+=data.size();data.clear();}
    void retireData() {
        while(!data.empty() && !engine.current(data.front())) {
            data.pop_front();++dataDiscarded;
        }
    }
};
Stream& stream(jlong handle) {if(!handle)throw std::runtime_error("DMR closed");return *reinterpret_cast<Stream*>(handle);}
void fail(JNIEnv* env,const std::exception& e) {env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());}
std::string string(JNIEnv* e,jstring value) {
    if(!value)throw std::invalid_argument("Missing DMR source ID");
    auto p=e->GetStringUTFChars(value,nullptr);if(!p)throw std::runtime_error("DMR source allocation failed");
    std::string result(p);e->ReleaseStringUTFChars(value,p);return result;
}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_open(JNIEnv* e,jobject,jstring id,jstring segment,jint rate,jlong center,jlong channel,jlong first,jlong ticket) {
    try {auto result=std::make_unique<Stream>();result->engine.start({string(e,id),string(e,segment),rate,center,channel,{}},first,ticket);return reinterpret_cast<jlong>(result.release());}
    catch(const std::exception& ex){fail(e,ex);return 0;}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_openPooled(
    JNIEnv* e, jobject, jstring id, jstring segment, jint rate, jlong center, jlong channel,
    jlong origin, jlong ticket) {
    try {
        auto result = std::make_unique<Stream>();
        result->engine.startPcm({string(e,id), string(e,segment), rate, center, channel, {}},
                                origin, ticket);
        return reinterpret_cast<jlong>(result.release());
    } catch (const std::exception& ex) {
        fail(e,ex);
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_processPcm(
    JNIEnv* e, jobject, jlong h, jshortArray pcm, jint count, jlong firstPcm,
    jlong inputFirst, jlong inputThrough, jlong ticket) {
    try {
        zare::DmrDiscriminatorBlock block;
        if (!pcm || count < 0 || size_t(count) > block.Capacity ||
            e->GetArrayLength(pcm) < count || firstPcm < 0 || inputFirst < 0 ||
            inputThrough < 0 || ticket < 0)
            throw std::invalid_argument("Invalid DMR pool PCM block");
        block.first = firstPcm;
        block.count = count;
        if (count) e->GetShortArrayRegion(pcm, 0, count, block.pcm.data());
        if (e->ExceptionCheck()) return false;
        auto& s = stream(h);
        if (!s.engine.pushPcm(block, inputFirst, inputThrough, ticket)) return false;
        s.collectAudio(ticket);
        return true;
    } catch (const std::exception& ex) {
        fail(e,ex);
        return false;
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_setIgnorePrivacyMute(JNIEnv* e,jobject,jlong h,jboolean value) {
    try { auto& s=stream(h);s.out.clear();s.clearData();s.engine.setIgnorePrivacyMute(value); }catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_setAesKey(JNIEnv* e,jobject,jlong h,jint id,jbyteArray bytes) {
    std::array<uint8_t,32> key{};
    try {
        if(!bytes || e->GetArrayLength(bytes)!=32 || id<0 || id>255)throw std::invalid_argument("DMR AES key needs 32 bytes and ID 0..255");
        e->GetByteArrayRegion(bytes,0,32,reinterpret_cast<jbyte*>(key.data()));
        if(!e->ExceptionCheck()){auto& s=stream(h);s.out.clear();s.clearData();s.engine.setAesKey(key.data(),id);}
    } catch(const std::exception& ex){fail(e,ex);}
    zare::wipe(key.data(),key.size());
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_setKey(JNIEnv* e,jobject,jlong h,jint algorithm,jint id,jbyteArray bytes) {
    std::array<uint8_t,32> key{};
    try {
        auto& s=stream(h);s.out.clear();s.clearData();s.engine.setKey(nullptr,0,-1,-1);
        auto size=zare::dmrProfileBytes(algorithm);
        if(!bytes || !size || e->GetArrayLength(bytes)!=jint(size) || id<0 || id>255)
            throw std::invalid_argument("Unsupported DMR key profile or size");
        e->GetByteArrayRegion(bytes,0,size,reinterpret_cast<jbyte*>(key.data()));
        if(!e->ExceptionCheck())s.engine.setKey(key.data(),size,algorithm,id);
    }catch(const std::exception& ex){fail(e,ex);}
    zare::wipe(key.data(),key.size());
}
// Independent optional speech API. The original PCM/call/data array layouts
// are unchanged. This is an in-process JNI bridge, never the IPC schema.
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_speechApiVersion(JNIEnv*,jobject) {return 1;}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_enableSpeechUnits(JNIEnv* e,jobject,jlong h,jboolean enabled) {
    try {stream(h).engine.enableSpeechUnits(enabled);}catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_speechRevision(JNIEnv* e,jobject,jlong h) {
    try {return jlong(stream(h).engine.speechRevision());}catch(const std::exception& ex){fail(e,ex);return -1;}
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_readSpeech(JNIEnv* e,jobject,jlong h,jlong ticket,jlongArray fields,jbyteArray bits) {
    constexpr int bitWidth=11, capacity=zare::DmrSpeechQueue::Capacity;
    try {
        if(ticket<0 || !fields || !bits || e->GetArrayLength(fields)<16*capacity ||
           e->GetArrayLength(bits)<bitWidth*capacity)
            throw std::invalid_argument("DMR speech drain capacity");
        // Retain the v1 16-field shape for existing tests/callers.
        const int width=e->GetArrayLength(fields)>=26*capacity?26:16;
        auto& engine=stream(h).engine;
        auto events=engine.drainSpeech(ticket);
        int count=0;
        for(auto& route:events) {
            auto& a=route.event;
            if(engine.current(route)) {
                const auto& u=a.unit;
                jlong f[26]={jlong(a.kind),jlong(u.profile),jlong(u.token),jlong(u.ordinal),
                    jlong(u.quality.first),jlong(u.quality.total),jlong(u.quality.erasure),
                    jlong(a.revision),jlong(route.generation),jlong(route.position.sample),
                    jlong(route.position.third),jlong(a.pcmIndex),jlong(a.activityId),
                    jlong(a.slot),jlong(a.protectedVoice),jlong(a.keyApplied),
                    jlong(a.codecCall),jlong(a.source),jlong(a.target),jlong(a.color),
                    jlong(a.inputKind),jlong(a.group),jlong(a.slotKnown),jlong(a.algorithm),
                    jlong(a.keyId),jlong(a.noAlgorithmHeader)};
                if(!e->ExceptionCheck()) {
                    e->SetLongArrayRegion(fields,count*width,width,f);
                    if(!e->ExceptionCheck())
                        e->SetByteArrayRegion(bits,count*bitWidth,bitWidth,
                            reinterpret_cast<const jbyte*>(u.bits.data()));
                }
                ++count;
            }
            zare::wipe(a.unit.bits.data(),a.unit.bits.size());
        }
        return e->ExceptionCheck()?0:count;
    }catch(const std::exception& ex){fail(e,ex);return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_speechStats(JNIEnv* e,jobject,jlong h,jlongArray fields) {
    try {
        if(!fields || e->GetArrayLength(fields)<3)throw std::invalid_argument("DMR speech stats capacity");
        auto& engine=stream(h).engine;
        jlong f[]={jlong(engine.voiceStats().admitted),jlong(engine.voiceStats().emitted),jlong(engine.speechDrops())};
        e->SetLongArrayRegion(fields,0,3,f);
    }catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_process(JNIEnv* e,jobject,jlong h,jbyteArray iq,jint bytes,jlong first,jlong ticket) {
    try {
        auto& s=stream(h);if(!iq || bytes<=0 || bytes>32768 || bytes%2 || e->GetArrayLength(iq)<bytes || first<0 || ticket<0)throw std::invalid_argument("Invalid DMR IQ block");
        e->GetByteArrayRegion(iq,0,bytes,reinterpret_cast<jbyte*>(s.iq.data()));if(e->ExceptionCheck())return false;
        if(!s.engine.push(s.iq.data(),bytes,first,ticket))return false;
        s.collectAudio(ticket);
        return true;
    }catch(const std::exception& ex){fail(e,ex);return false;}
}

// Separate, versioned data ABI. Voice arrays and the call journal are unchanged.
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_dataApiVersion(JNIEnv*,jobject) {return 5;}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_readData(JNIEnv* e,jobject,jlong h,jlong ticket,jlongArray fields,jbyteArray text) {
    try {
        auto& s=stream(h);
        if(ticket<0 || !fields || e->GetArrayLength(fields)<28 || !text || e->GetArrayLength(text)<4096)
            throw std::invalid_argument("DMR data output bound");
        s.retireData();
        if(s.data.empty())for(auto& a:s.engine.drainData(ticket))s.data.push_back(std::move(a));
        s.retireData();
        if(s.data.empty() || s.data.front().ticket!=uint64_t(ticket))return false;
        const auto& a=s.data.front();const auto& v=a.event;
        if(v.text.size()>4096)throw std::runtime_error("DMR text output bound");
        const jlong out[]={5,int(v.kind),int(v.protection),int(v.format),int(v.reason),
            jlong(a.firstPosition.sample),a.firstPosition.third,jlong(a.lastPosition.sample),a.lastPosition.third,
            v.source,v.destination,v.addressesKnown,v.slotKnown?v.slot:-1,v.color,v.inputKind,v.group,v.dpf,v.sap,
            v.validation,v.duplicate,v.ipId,v.messageSequence,v.transmittedUtcMillis.has_value(),v.transmittedUtcMillis.value_or(0),
            jlong(a.ticket),jlong(a.generation),jlong(a.inputGeneration),jlong(v.text.size())};
        // Standard UTF-8 bytes, NOT JNI Modified UTF-8; supplementary Unicode survives.
        e->SetLongArrayRegion(fields,0,28,out);
        if(!e->ExceptionCheck() && !v.text.empty())
            e->SetByteArrayRegion(text,0,jint(v.text.size()),reinterpret_cast<const jbyte*>(v.text.data()));
        if(e->ExceptionCheck())return false;
        s.data.pop_front();return true;
    }catch(const std::exception& ex){fail(e,ex);return false;}
}
// Review output has its own bounded queue and JNI entry point; never a verified data event.
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_showUnverified(JNIEnv* e,jobject,jlong h,jboolean value) {
    try{auto& s=stream(h);s.engine.showUnverified(value);if(!value)s.review.clear();}catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_readUnverified(JNIEnv* e,jobject,jlong h,jlong ticket,jlongArray fields,jbyteArray bytes) {
    try {
        auto& s=stream(h);
        if(ticket<0 || !fields || e->GetArrayLength(fields)<28 || !bytes || e->GetArrayLength(bytes)<4096)throw std::invalid_argument("DMR review bound");
        while(!s.review.empty() && !s.engine.current(s.review.front()))s.review.pop_front();
        if(s.review.empty())for(auto& a:s.engine.drainUnverified(ticket))s.review.push_back(std::move(a));
        while(!s.review.empty() && !s.engine.current(s.review.front()))s.review.pop_front();
        if(s.review.empty())return false;
        const auto& a=s.review.front();const auto& v=a.event;
        if(v.payload.size()>1524)throw std::runtime_error("DMR review payload bound");
        const jlong out[]={5,int(v.kind),int(v.protection),int(v.format),int(v.reason),
            jlong(a.firstPosition.sample),a.firstPosition.third,jlong(a.lastPosition.sample),a.lastPosition.third,
            v.source,v.destination,v.addressesKnown,v.slotKnown?v.slot:-1,v.color,v.inputKind,v.group,v.dpf,v.sap,
            v.validation,0,-1,-1,0,0,jlong(a.ticket),jlong(a.generation),jlong(a.inputGeneration),jlong(v.payload.size())};
        e->SetLongArrayRegion(fields,0,28,out);
        if(!v.payload.empty())e->SetByteArrayRegion(bytes,0,jint(v.payload.size()),reinterpret_cast<const jbyte*>(v.payload.data()));
        if(e->ExceptionCheck())return false;s.review.pop_front();return true;
    }catch(const std::exception& ex){fail(e,ex);return false;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_dataDiagnostics(JNIEnv* e,jobject,jlong h,jlongArray fields) {
    try {
        if(!fields || e->GetArrayLength(fields)<18)throw std::invalid_argument("DMR data diagnostics bound");
        auto& s=stream(h);s.retireData();const auto d=s.engine.dataStats();
        const jlong out[]={jlong(d.headers),jlong(d.fecFailures),jlong(d.headerCrcFailures),jlong(d.packetCrcFailures),
            jlong(d.malformed),jlong(d.sequenceFailures),jlong(d.incomplete),jlong(d.timeouts),jlong(d.unsupported),
            jlong(d.packets),jlong(d.messages),jlong(d.duplicates),jlong(d.outputDrops),jlong(d.discardedEvents),
            jlong(s.engine.stats().dataOutputDrops),jlong(s.dataDiscarded),jlong(s.engine.generation()),jlong(s.engine.voiceInputRevision())};
        e->SetLongArrayRegion(fields,0,18,out);
    }catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_read(JNIEnv* e,jobject,jlong h,jlong ticket,jshortArray pcm,jlongArray fields) {
    try {
        auto& s=stream(h);if(s.out.empty())return false;
        if(!pcm || !fields || e->GetArrayLength(pcm)<160 || e->GetArrayLength(fields)<14)throw std::invalid_argument("DMR output array bound");
        auto& a=s.out.front();if(a.ticket!=uint64_t(ticket) || !s.engine.current(a)){s.out.clear();return false;}
        auto& f=a.voice;
        if(f.decrypted && e->GetArrayLength(fields)<21){s.out.pop_front();throw std::invalid_argument("Keyed DMR requires Voice API 6 output");}
        if(f.decrypted && f.algorithm!=0x25 && e->GetArrayLength(fields)<23){s.out.pop_front();throw std::invalid_argument("Keyed profile requires Voice API 8 output");}
        const jlong meta[]={jlong(a.observedPosition.sample),a.observedPosition.third,jlong(f.call),jlong(f.pcmIndex),f.slot,f.source,f.target,f.color,f.group,f.concealed,f.corrections,jlong(a.ticket),jlong(a.generation),jlong(f.inputSample),f.privacy,f.privacyOverride,f.inputKind,f.slotKnown,jlong(f.inputGeneration),f.decrypted,f.keyId,jlong(f.activityId),f.algorithm,f.noAlgorithmHeader};
        e->SetShortArrayRegion(pcm,0,160,f.pcm.data());e->SetLongArrayRegion(fields,0,e->GetArrayLength(fields)>=24?24:e->GetArrayLength(fields)>=23?23:(e->GetArrayLength(fields)>=22?22:(e->GetArrayLength(fields)>=21?21:(e->GetArrayLength(fields)>=19?19:(e->GetArrayLength(fields)>=16?16:14)))),meta);
        if(e->ExceptionCheck())return false;s.out.pop_front();return true;
    }catch(const std::exception& ex){fail(e,ex);return false;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_status(JNIEnv* e,jobject,jlong h,jlongArray fields) {
    try {if(!fields || e->GetArrayLength(fields)<14)throw std::invalid_argument("DMR status bound");auto states=stream(h).engine.slotStatus();jlong out[18]{};
        for(int n=0;n<2;++n){auto& s=states[n];int p=n*7;out[p]=s.valid;out[p+1]=s.privacy;out[p+2]=s.source;out[p+3]=s.target;out[p+4]=s.colorCode;out[p+5]=s.group;out[p+6]=s.generation;out[14+n*2]=s.inputKind;out[15+n*2]=s.slotKnown;}
        e->SetLongArrayRegion(fields,0,e->GetArrayLength(fields)>=18?18:14,out);
    }catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_finish(JNIEnv* e,jobject,jlong h,jlong ticket) {try {stream(h).engine.finish(ticket);}catch(const std::exception& ex){fail(e,ex);}}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_close(JNIEnv*,jobject,jlong h) {delete reinterpret_cast<Stream*>(h);}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_diagnostics(JNIEnv* e,jobject,jlong h,jlongArray fields) {
    try {
        if(!fields || e->GetArrayLength(fields)<8)throw std::invalid_argument("DMR diagnostics bound");
        auto& engine=stream(h).engine;auto s=engine.voiceStats();
        const jlong out[]={jlong(s.frames),jlong(s.suppressed),jlong(s.emitted),jlong(s.concealed),jlong(s.crcFailures),jlong(s.signalingFailures),jlong(s.callStarts),jlong(s.audioDrops+engine.stats().outputDrops),jlong(engine.voiceInputRevision()),jlong(s.privacyHeaders),jlong(s.privacyFailures),jlong(s.decrypted),jlong(s.cryptoWithheld)};
        e->SetLongArrayRegion(fields,0,e->GetArrayLength(fields)>=13?13:(e->GetArrayLength(fields)>=9?9:8),out);
    }catch(const std::exception& ex){fail(e,ex);}
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_enableCallEvents(JNIEnv* e,jobject,jlong h) {
    try {stream(h).engine.enableCallEvents();}catch(const std::exception& ex){fail(e,ex);}
}
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_readEvent(JNIEnv* e,jobject,jlong h,jlong ticket,jlongArray fields) {
    try {
        auto& s=stream(h);
        if(!fields || e->GetArrayLength(fields)<16)throw std::invalid_argument("DMR event array bound");
        if(s.events.empty())for(auto& a:s.engine.drainEvents(ticket))s.events.push_back(a);
        if(s.events.empty())return false;
        const auto& a=s.events.front();if(a.ticket!=uint64_t(ticket)){s.events.clear();return false;}
        const auto& v=a.event;
        const jlong out[]={int(v.kind),int(v.reason),jlong(a.position.sample),a.position.third,jlong(v.id),v.slot,
            v.source,v.target,v.color,v.privacy,v.group,v.inputKind,v.slotKnown,v.decrypted,v.keyId,jlong(a.ticket),v.algorithm,v.noAlgorithmHeader};
        if(v.decrypted && v.algorithm!=0x25 && e->GetArrayLength(fields)<17)throw std::invalid_argument("Keyed profile requires Voice API 8 event output");
        e->SetLongArrayRegion(fields,0,e->GetArrayLength(fields)>=18?18:e->GetArrayLength(fields)>=17?17:16,out);if(e->ExceptionCheck())return false;s.events.pop_front();return true;
    }catch(const std::exception& ex){fail(e,ex);return false;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_cryptoStatus(JNIEnv* e,jobject,jlong h,jlongArray fields) {
    try {
        if(!fields || e->GetArrayLength(fields)<8)throw std::invalid_argument("DMR crypto status array bound");
        jlong out[8];for(int i=0;i<2;++i){auto status=stream(h).engine.keyStatus(i);for(int n=0;n<4;++n)out[i*4+n]=status[n];}
        e->SetLongArrayRegion(fields,0,8,out);
    }catch(const std::exception& ex){fail(e,ex);}
}

// Optional fixed-size signalling snapshot. All positions use the existing IQ clock mapper.
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_core_decoders_voice_NativeDmr_signalStatus(
        JNIEnv* e,jobject,jlong h,jlong ticket,jlongArray fields) {
    try {
        constexpr int size = 30;
        if (!fields || e->GetArrayLength(fields) != size) throw std::invalid_argument("DMR signalling bound");
        auto& engine = stream(h).engine;
        const auto* state = engine.signalling(ticket);
        if (!state || (state->idle.color < 0 && !state->shortLc.count && !state->control.count)) return false;
        jlong out[size]{};
        auto position = [&](int index,uint64_t sample) {
            const auto point = engine.position(sample);
            out[index] = jlong(point.sample);
            out[index+1] = point.third;
        };
        const auto& idle = state->idle;
        out[0] = idle.color;
        if (idle.color >= 0) {
            out[1] = idle.slotMask;
            out[2] = jlong(idle.count[0]);
            out[3] = jlong(idle.count[1]);
            position(4,idle.first);
            position(6,idle.last);
        }
        const auto& lc = state->shortLc;
        if (lc.count) {
            out[8] = jlong(lc.count);
            out[9] = lc.value;
            position(10,lc.last);
        }
        const auto& control = state->control;
        if (control.count) {
            out[12] = jlong(control.count);
            out[13] = control.slot;
            out[14] = control.color;
            out[15] = control.inputKind;
            position(16,control.last);
            for (size_t i=0; i<control.bytes.size(); ++i) out[18+i] = control.bytes[i];
        }
        e->SetLongArrayRegion(fields,0,size,out);
        return !e->ExceptionCheck();
    } catch(const std::exception& ex) {fail(e,ex);return false;}
}
