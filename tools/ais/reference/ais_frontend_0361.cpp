// Frozen Zare 0.36.1 native AIS frontend, test-only. GPL-3.0-or-later.
#include <jni.h>
#include <array>
#include <vector>
#include <cmath>
#include <cstdint>
namespace {
constexpr double pi=3.14159265358979323846;
struct Fir {
    std::vector<double> taps,realHistory,imagHistory;
    int factor,position=0,phase=0;
    double real=0,imag=0;
    Fir(int size,double cutoff,double rate,int decimation):taps(size),realHistory(size),imagHistory(size),factor(decimation) {
        double f=cutoff/rate,sum=0;
        for(int k=0;k<size;k++) {
            int t=k-(size-1)/2;
            taps[k]=(t==0?2*f:std::sin(2*pi*f*t)/(pi*t))*(.54-.46*std::cos(2*pi*k/(size-1)));
            sum+=taps[k];
        }
        for(auto& value:taps)value/=sum;
    }
    bool push(double r,double i) {
        realHistory[position]=r;imagHistory[position]=i;position=(position+1)%taps.size();
        if(++phase<factor)return false;
        phase=0;double sr=0,si=0;int at=position;
        for(size_t k=0;k<taps.size();k++) {
            if(--at<0)at=taps.size()-1;
            sr+=realHistory[at]*taps[k];si+=imagHistory[at]*taps[k];
        }
        real=sr;imag=si;return true;
    }
};
struct Channel {
    Fir filter{129,12000,128000,4};
    double cosine,sine,oscR=1,oscI=0,previousR=0,previousI=0;
    int ticks=0,count=0;
    bool previous=false;
    std::array<jboolean,512> levels{};
    std::array<jint,512> offsets{};
    explicit Channel(int64_t offset) {
        double angle=-2*pi*offset/128000;
        cosine=std::cos(angle);sine=std::sin(angle);
    }
    void push(double r,double i,int sample) {
        double real=r*oscR-i*oscI,imag=i*oscR+r*oscI;
        double nr=oscR*cosine-oscI*sine;
        oscI=oscI*cosine+oscR*sine;oscR=nr;
        if(++ticks==4096) {
            double norm=std::hypot(oscR,oscI);oscR/=norm;oscI/=norm;ticks=0;
        }
        if(!filter.push(real,imag))return;
        double x=filter.real,y=filter.imag;
        if(previous) {
            double fm=std::atan2(y*previousR-x*previousI,x*previousR+y*previousI);
            levels[count]=fm>=0;offsets[count]=sample;count++;
        }
        previousR=x;previousI=y;previous=true;
    }
};
struct Bank {
    Fir coarse;
    std::array<Channel,2> channels;
    std::array<double,256> values;
    Bank(int rate,int64_t center):coarse(32*(rate/128000)+1,48000,rate,rate/128000),
        channels{Channel(161975000-center),Channel(162025000-center)} {
        for(int i=0;i<256;i++)values[i]=(i-127.5)/127.5;
    }
};
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_create(JNIEnv*,jobject,jint rate,jlong center) {
    if((rate!=1024000 && rate!=2048000) || center<161990000 || center>162010000)return 0;
    try {return reinterpret_cast<jlong>(new Bank(rate,center));}catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_processNative(JNIEnv* env,jobject,jlong handle,jbyteArray bytes,jint count,jobjectArray levels,jobjectArray offsets,jintArray counts) {
    if(!handle || count<1 || count>16384 || env->GetArrayLength(bytes)<2*count) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid native AIS input");return;
    }
    auto* bank=reinterpret_cast<Bank*>(handle);
    std::array<jbyte,32768> input;
    env->GetByteArrayRegion(bytes,0,2*count,input.data());
    if(env->ExceptionCheck())return;
    for(auto& channel:bank->channels)channel.count=0;
    for(int n=0;n<count;n++) {
        double r=bank->values[static_cast<uint8_t>(input[2*n])],i=bank->values[static_cast<uint8_t>(input[2*n+1])];
        if(bank->coarse.push(r,i))for(auto& channel:bank->channels)channel.push(bank->coarse.real,bank->coarse.imag,n);
    }
    std::array<jint,2> sizes{};
    for(int c=0;c<2;c++) {
        auto output=static_cast<jbooleanArray>(env->GetObjectArrayElement(levels,c));
        if(!output)return;
        auto indices=static_cast<jintArray>(env->GetObjectArrayElement(offsets,c));
        if(!indices){env->DeleteLocalRef(output);return;}
        auto& channel=bank->channels[c];sizes[c]=channel.count;
        env->SetBooleanArrayRegion(output,0,channel.count,channel.levels.data());
        env->SetIntArrayRegion(indices,0,channel.count,channel.offsets.data());
        env->DeleteLocalRef(output);env->DeleteLocalRef(indices);
        if(env->ExceptionCheck())return;
    }
    env->SetIntArrayRegion(counts,0,2,sizes.data());
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_destroy(JNIEnv*,jobject,jlong handle) {delete reinterpret_cast<Bank*>(handle);}
