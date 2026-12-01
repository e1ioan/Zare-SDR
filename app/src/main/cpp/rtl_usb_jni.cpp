#include <jni.h>
#include <cstdint>
#include <vector>
#include <array>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <chrono>
#include <cstring>
#include <cstdio>
#include "usb_iq_mailbox.h"
extern "C" {
#include "rtl-sdr.h"
unsigned int rtlsdr_android_transfer_errors(rtlsdr_dev_t*);
int rtlsdr_open_android_fd(rtlsdr_dev_t **, int);
}
static int gain_index(rtlsdr_dev_t* d,int index) {
    int n=rtlsdr_get_tuner_gains(d,nullptr);
    if(index<0 || index>=n)return -2;
    std::vector<int> gains(n);
    rtlsdr_get_tuner_gains(d,gains.data());
    return rtlsdr_set_tuner_gain(d,gains[index]);
}
struct UsbStream {
    rtlsdr_dev_t* dev;
    UsbIqMailbox mailbox;
    std::thread worker;
    uint32_t finalUsbErrors = 0;
    explicit UsbStream(rtlsdr_dev_t* d):dev(d) {}
    void start() {
        worker=std::thread([this] {
            int result=rtlsdr_read_async(dev,receive,this,8,32768);
            mailbox.complete(result);
        });
    }
    static void receive(unsigned char* data,uint32_t count,void* context) {
        auto* self=static_cast<UsbStream*>(context);
        if(!self->mailbox.push(data,count))rtlsdr_cancel_async(self->dev);
    }
    void shutdown() {
        mailbox.requestClose();
        // Retry until read_async is entered, preserving immediate Stop safety.
        while(worker.joinable() && !mailbox.isDone()){rtlsdr_cancel_async(dev);mailbox.waitDone();}
        if(worker.joinable())worker.join();
        if(dev){finalUsbErrors=rtlsdr_android_transfer_errors(dev);rtlsdr_close(dev);dev=nullptr;}
    }
    ~UsbStream(){shutdown();}
};
static UsbStream* stream(jlong h) {return reinterpret_cast<UsbStream*>(h);}
static rtlsdr_dev_t* device(jlong h) { return stream(h)->dev; }
static void open_error(JNIEnv* env,const char* stage,int code) {
    char message[160];
    std::snprintf(message,sizeof(message),"Built-in USB %s failed (%d)",stage,code);
    env->ThrowNew(env->FindClass("java/io/IOException"),message);
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeRtl_openDevice(JNIEnv* env,jobject,jint fd) {
    rtlsdr_dev_t* d=nullptr;
    int result=rtlsdr_open_android_fd(&d,fd);
    if(result<0){open_error(env,"open/initial control",result);return 0;}
    try {return reinterpret_cast<jlong>(new UsbStream(d));}
    catch(...) {rtlsdr_close(d);open_error(env,"state creation",-1);return 0;}
}
extern "C" JNIEXPORT jobjectArray JNICALL Java_dev_carpathian_sdr_NativeRtl_identity(JNIEnv* env,jobject,jlong h) {
    char manufacturer[256]={},product[256]={},serial[256]={},tuner[16]={},status[16]={};
    int result=rtlsdr_get_usb_strings(device(h),manufacturer,product,serial);
    manufacturer[255]=product[255]=serial[255]=0;
    std::snprintf(tuner,sizeof(tuner),"%d",static_cast<int>(rtlsdr_get_tuner_type(device(h))));
    std::snprintf(status,sizeof(status),"%d",result);
    auto out=env->NewObjectArray(5,env->FindClass("java/lang/String"),nullptr);
    if(!out)return nullptr;
    const char* fields[]={manufacturer,product,serial,tuner,status};
    for(int i=0;i<5;i++) {auto value=env->NewStringUTF(fields[i]);if(!value)return nullptr;env->SetObjectArrayElement(out,i,value);env->DeleteLocalRef(value);}
    return out;
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeRtl_start(JNIEnv* env,jobject,jlong h,jint rate,jlong hz,jint gain) {
    auto* state=stream(h);auto* d=state->dev;
    int result=0;
    const char* stage="sample rate";
    result=rtlsdr_set_sample_rate(d,rate);
    if(result>=0){stage="frequency";result=rtlsdr_set_center_freq(d,hz);}
    if(result>=0){stage="gain mode";result=rtlsdr_set_tuner_gain_mode(d,gain<0?0:1);}
    if(result>=0){stage="digital AGC";result=rtlsdr_set_agc_mode(d,0);}
    if(result>=0 && gain>=0){stage="gain";result=gain_index(d,gain);}
    if(result>=0){stage="endpoint buffer reset";result=rtlsdr_reset_buffer(d);}
    if(result<0){open_error(env,stage,result);return;}
    try {state->start();}
    catch(...) {open_error(env,"worker creation",-1);}
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_read(JNIEnv* e,jobject,jlong h,jbyteArray out,jlongArray metadata) {
    if(!h || e->GetArrayLength(out)<32768 || e->GetArrayLength(metadata)<UsbIqMailbox::fields) {
        e->ThrowNew(e->FindClass("java/lang/IllegalArgumentException"),"Invalid USB read buffer");return -1;
    }
    UsbIqMailbox::Buffer data;UsbIqMailbox::Info info;
    int count=stream(h)->mailbox.pop(data,info);
    // Java copies can hit GC/safepoints. No USB queue lock is held here.
    if(count>0)e->SetByteArrayRegion(out,0,count,reinterpret_cast<jbyte*>(data.data()));
    if(!e->ExceptionCheck()) {
        std::array<jlong,UsbIqMailbox::fields> values;
        for(size_t i=0;i<values.size();i++)values[i]=info[i];
        e->SetLongArrayRegion(metadata,0,values.size(),values.data());
    }
    return count;
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_gainCount(JNIEnv*,jobject,jlong h) {return rtlsdr_get_tuner_gains(device(h),nullptr);}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_tune(JNIEnv*,jobject,jlong h,jlong hz) {return rtlsdr_set_center_freq(device(h),hz);}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_gain(JNIEnv*,jobject,jlong h,jint index) {
    int r=rtlsdr_set_tuner_gain_mode(device(h),index<0?0:1);
    return r<0?r:(index<0?0:gain_index(device(h),index));
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_carpathian_sdr_NativeRtl_rateCounters(JNIEnv* env,jobject,jlong h) {
    auto* state=stream(h);
    const jlong values[]={state->mailbox.snapshot()[9],rtlsdr_android_transfer_errors(state->dev)};
    auto out=env->NewLongArray(2);
    if(out)env->SetLongArrayRegion(out,0,2,values);
    return out;
}

extern "C" JNIEXPORT jlongArray JNICALL Java_dev_carpathian_sdr_NativeRtl_close(JNIEnv* env,jobject,jlong h) {
    auto* state=stream(h);state->shutdown();auto info=state->mailbox.snapshot();auto errors=state->finalUsbErrors;delete state;
    std::array<jlong,UsbIqMailbox::fields+1> values;
    for(size_t i=0;i<info.size();i++)values[i]=info[i];
    values.back()=errors;
    auto out=env->NewLongArray(values.size());if(out)env->SetLongArrayRegion(out,0,values.size(),values.data());return out;
}
