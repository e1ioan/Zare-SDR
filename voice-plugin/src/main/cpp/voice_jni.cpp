// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr/codec/dmr_codec.h"
#include "ysf/codec.h"
#include "dstar/codec.h"
#include <jni.h>
#include <algorithm>
#include <map>
#include <memory>
#include <stdexcept>
#include <vector>

namespace {
using namespace zare::speech;
struct Session {
    Profile profile;
    uint64_t next;
    std::unique_ptr<zare::DmrCodec> dmr;
    std::unique_ptr<ysf::Codec> ysf;
    std::unique_ptr<dstar::Codec> dstar;
};
struct CodecState {
    std::map<uint64_t, Session> sessions;

    Result unit(const Unit& u) {
        auto it = sessions.find(u.token);
        if (it == sessions.end() || it->second.profile != u.profile ||
            it->second.next != u.ordinal)
            throw std::invalid_argument("Voice sequence");
        auto& s = it->second;
        Result result;
        if (s.dmr) result = s.dmr->decode(u);
        else if (s.dstar) result = s.dstar->decode(u);
        else if (!s.ysf->decode(u, result)) throw std::invalid_argument("Voice unit");
        ++s.next;
        return result;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_carpathian_sdr_voice_CodecNative_open(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new CodecState);
}
extern "C" JNIEXPORT void JNICALL
Java_dev_carpathian_sdr_voice_CodecNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<CodecState*>(handle);
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_carpathian_sdr_voice_CodecNative_process(JNIEnv* env, jobject, jlong handle,
                                                 jlongArray records, jbyteArray bits) {
    auto& state = *reinterpret_cast<CodecState*>(handle);
    constexpr int width = 7, replyWidth = 163, bytes = 11;
    try {
        if (!records || !bits) throw std::invalid_argument("Voice batch");
        int size = env->GetArrayLength(records);
        int n = size / width;
        if (size % width || n < 1 || n > 64 || env->GetArrayLength(bits) != n*bytes)
            throw std::invalid_argument("Voice batch size");
        std::vector<jlong> f(size), reply(n*replyWidth, 0);
        env->GetLongArrayRegion(records, 0, size, f.data());
        for (int i=0; i<n; ++i) {
            const auto* row = f.data()+i*width;
            auto* out = reply.data()+i*replyWidth;
            out[0]=row[2]; out[1]=row[3]; out[2]=-1;
            if (row[0]==0) { state.sessions.clear(); continue; }
            if (row[1]<1 || row[1]>4 || row[2]<=0 || row[3]<0)
                throw std::invalid_argument("Voice identity");
            auto profile=static_cast<Profile>(row[1]);
            uint64_t token=row[2], ordinal=row[3];
            if (row[0]==1) {
                if (state.sessions.size()>=2 || state.sessions.count(token))
                    throw std::invalid_argument("Voice session limit");
                Session s{profile, ordinal, nullptr, nullptr, nullptr};
                if (profile==Profile::DmrAmbe2450) s.dmr=std::make_unique<zare::DmrCodec>();
                else if (profile==Profile::DstarAmbe2400) s.dstar=std::make_unique<dstar::Codec>();
                else { s.ysf=std::make_unique<ysf::Codec>(); s.ysf->start(token, ordinal); }
                state.sessions.emplace(token,std::move(s));
            } else if (row[0]==3) {
                auto it=state.sessions.find(token);
                // Closing a retired token is idempotent. A late close may never
                // reset a newer call belonging to the same authorized client.
                if (it==state.sessions.end()) continue;
                if (it->second.profile!=profile || it->second.next!=ordinal)
                    throw std::invalid_argument("Voice end sequence");
                state.sessions.erase(it);
            } else if (row[0]==2) {
                if (row[4]<0 || row[5]<row[4] || row[5]>88 || row[6]<0 || row[6]>1)
                    throw std::invalid_argument("Voice quality");
                if (profile==Profile::DstarAmbe2400 && (row[4]>3 || row[5]-row[4]>3)) throw std::invalid_argument("D-STAR correction count");
                Unit u;
                u.profile=profile;u.token=token;u.ordinal=ordinal;
                u.quality={static_cast<uint8_t>(row[4]),static_cast<uint8_t>(row[5]),row[6]==1};
                env->GetByteArrayRegion(bits,i*bytes,bytes,reinterpret_cast<jbyte*>(u.bits.data()));
                if ((u.quality.erasure && std::any_of(u.bits.begin(),u.bits.end(),[](auto b){return b!=0;})) ||
                    (profile!=Profile::YsfImbe4400 && ((u.bits[6]&127) ||
                    std::any_of(u.bits.begin()+7,u.bits.end(),[](auto b){return b!=0;}))))
                    throw std::invalid_argument("Voice bit padding");
                auto result=state.unit(u);
                out[2]=static_cast<int>(result.outcome);
                std::copy(result.pcm.begin(),result.pcm.end(),out+3);
            } else throw std::invalid_argument("Voice lifecycle");
        }
        auto result=env->NewLongArray(reply.size());
        if (result) env->SetLongArrayRegion(result,0,reply.size(),reply.data());
        return result;
    } catch (...) {
        state.sessions.clear();
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid voice request");
        return nullptr;
    }
}
