// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../../../native/balloon/ssdv_assembler.h"
#include <jni.h>
#include <memory>
#include <stdexcept>
using namespace sdr::balloon;
namespace {
SsdvAssembler& owner(jlong h) {if(!h) throw std::invalid_argument("Closed image owner");return *reinterpret_cast<SsdvAssembler*>(h);}
template<class F> auto guard(JNIEnv* e,F f)->decltype(f()) {
 try {return f();} catch(const std::exception& x) {if(!e->ExceptionCheck()) e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),x.what());return {};}
}
void capacity(JNIEnv* e,jarray a,int n) {if(!a || e->GetArrayLength(a)<n) throw std::invalid_argument("Image buffer too small");}
void metadata(JNIEnv* e,jlongArray out,const ImageInfo& i) {
 capacity(e,out,18);
 const jlong v[]{i.callsign,i.imageId,i.width,i.height,jlong(i.uniquePackets),jlong(i.observedGaps),
 i.totalPackets?jlong(*i.totalPackets):-1,jlong(i.duplicates),jlong(i.correctedPackets),jlong(i.correctedSymbols),
 jlong(i.state),i.finalized?1:0,jlong(i.first.sample),jlong(i.last.sample),i.first.receivedMillis,i.last.frequencyHz,i.highestMcu,i.totalMcus};
 e->SetLongArrayRegion(out,0,18,v);
}
}
#define IMAGE(name) Java_dev_carpathian_sdr_BalloonImageNative_##name
extern "C" JNIEXPORT jlong JNICALL IMAGE(create)(JNIEnv* e,jobject,jlong session,jint packetLength) {return guard(e,[&]{auto p=std::make_unique<SsdvAssembler>(Limits{},size_t(packetLength));p->beginSession(session);return reinterpret_cast<jlong>(p.release());});}
extern "C" JNIEXPORT jint JNICALL IMAGE(accept)(JNIEnv* e,jobject,jlong h,jbyteArray data,jint offset,jlong session,jlong sample,jlong millis,jlong hz) {return guard(e,[&]{
 const auto length=owner(h).packetLength();capacity(e,data,length);if(offset<0 || offset>e->GetArrayLength(data)-jint(length)) throw std::invalid_argument("Invalid packet offset");
 std::vector<uint8_t> bytes(length);e->GetByteArrayRegion(data,offset,length,reinterpret_cast<jbyte*>(bytes.data()));
 if(e->ExceptionCheck())return jint(Admission::Invalid);
 return jint(owner(h).accept(bytes.data(),bytes.size(),{uint64_t(session),uint64_t(sample),millis,hz}));});}
extern "C" JNIEXPORT jint JNICALL IMAGE(info)(JNIEnv* e,jobject,jlong h,jint index,jlongArray out) {return guard(e,[&]{
 auto images=owner(h).images();if(index<0 || size_t(index)>=images.size())return jint(0);metadata(e,out,images[index]);return jint(1);});}
extern "C" JNIEXPORT jstring JNICALL IMAGE(callsign)(JNIEnv* e,jobject,jlong h,jlong call,jint id) {return guard(e,[&]()->jstring{
 for(const auto& i:owner(h).images())if(i.callsign==call && i.imageId==id)return e->NewStringUTF(i.callsignText.c_str());return nullptr;});}
extern "C" JNIEXPORT jbyteArray JNICALL IMAGE(snapshot)(JNIEnv* e,jobject,jlong h,jlong call,jint id,jlongArray out) {return guard(e,[&]()->jbyteArray{
 auto s=owner(h).snapshot(call,id);metadata(e,out,s.info);if(!s.decoded)return nullptr;
 auto result=e->NewByteArray(s.jpeg.size());if(result)e->SetByteArrayRegion(result,0,s.jpeg.size(),reinterpret_cast<const jbyte*>(s.jpeg.data()));return result;});}
extern "C" JNIEXPORT jboolean JNICALL IMAGE(releaseImage)(JNIEnv* e,jobject,jlong h,jlong call,jint id) {return guard(e,[&]{return owner(h).release(call,id);});}
extern "C" JNIEXPORT void JNICALL IMAGE(finish)(JNIEnv* e,jobject,jlong h) {guard(e,[&]{owner(h).finish();return true;});}
extern "C" JNIEXPORT void JNICALL IMAGE(close)(JNIEnv*,jobject,jlong h) {delete reinterpret_cast<SsdvAssembler*>(h);}

extern "C" JNIEXPORT void JNICALL IMAGE(expireBefore)(JNIEnv* e,jobject,jlong h,jlong sample) {guard(e,[&]{if(sample>0)owner(h).expireBefore(sample);return true;});}
extern "C" JNIEXPORT jint JNICALL IMAGE(apiVersion)(JNIEnv*,jobject) {return 2;}

extern "C" JNIEXPORT jboolean JNICALL IMAGE(acceptedInfo)(JNIEnv* e,jobject,jlong h,jlongArray out) {return guard(e,[&]{auto i=owner(h).lastAccepted();if(!i)return false;metadata(e,out,*i);return true;});}
