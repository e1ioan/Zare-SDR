#include <jni.h>
#include <atomic>
#include <array>
#include <thread>
#include <chrono>
#include <cstring>
extern "C" {
#include "rtl-sdr.h"
}
struct rtlsdr_dev {std::atomic<bool> cancel{false};std::atomic<unsigned int> errors{0};int mode=0;};
static std::atomic<int> live{0}, reads{0}, configured{0};
static std::atomic<long> frequency{0};
extern "C" {
unsigned int rtlsdr_android_transfer_errors(rtlsdr_dev_t* d){return d->errors.load();}
int rtlsdr_open_android_fd(rtlsdr_dev_t** d,int fd){if(fd<0)return -2;*d=new rtlsdr_dev;(*d)->mode=fd;live++;return 0;}
int rtlsdr_set_sample_rate(rtlsdr_dev_t* d,uint32_t){configured++;return d->mode==10? -7:0;}
int rtlsdr_set_center_freq(rtlsdr_dev_t* d,uint32_t hz){frequency=hz;return d->mode==11? -7:0;}
int rtlsdr_set_tuner_gain_mode(rtlsdr_dev_t* d,int){return d->mode==12? -7:0;}
int rtlsdr_set_agc_mode(rtlsdr_dev_t* d,int){return d->mode==13? -7:0;}
int rtlsdr_set_tuner_gain(rtlsdr_dev_t* d,int){return d->mode==14? -7:0;}
int rtlsdr_reset_buffer(rtlsdr_dev_t* d){return d->mode==15? -7:0;}
enum rtlsdr_tuner rtlsdr_get_tuner_type(rtlsdr_dev_t* d){return d->mode==20 || d->mode==21 ? RTLSDR_TUNER_R828D : RTLSDR_TUNER_R820T;}
int rtlsdr_get_usb_strings(rtlsdr_dev_t* d,char* manufacturer,char* product,char* serial){
 if(d->mode==21)return -7;
 std::strcpy(manufacturer,d->mode==20?"RTLSDRBlog":"Generic");
 std::strcpy(product,d->mode==20?"Blog V4":"RTL2838");std::strcpy(serial,"serial-123");return 0;
}
int rtlsdr_get_tuner_gains(rtlsdr_dev_t*,int* gains){if(gains){gains[0]=0;gains[1]=10;gains[2]=20;}return 3;}
int rtlsdr_cancel_async(rtlsdr_dev_t* d){d->cancel=true;return 0;}
int rtlsdr_close(rtlsdr_dev_t* d){delete d;live--;return 0;}
int rtlsdr_read_async(rtlsdr_dev_t* d,rtlsdr_read_async_cb_t callback,void* context,uint32_t,uint32_t){
 reads++;
 d->cancel=false; // Exercise cancellation before async startup.
 if(d->mode==3){d->errors++;return -7;}
 std::array<unsigned char,32768> data{};
 if(d->mode==5){callback(data.data(),1024,context);callback(data.data(),0,context);callback(data.data(),32768,context);while(!d->cancel)std::this_thread::sleep_for(std::chrono::milliseconds(1));return 0;}
 if(d->mode==2){callback(data.data(),3,context);return 0;}
 for(int i=0;i<64 && !d->cancel;i++) {data.fill(i);callback(data.data(),data.size(),context);std::this_thread::sleep_for(std::chrono::milliseconds(1));}
 while(!d->cancel)std::this_thread::sleep_for(std::chrono::milliseconds(1));return 0;
}
JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_readStarts(JNIEnv*,jclass){return reads;}
JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_configurations(JNIEnv*,jclass){return configured;}
JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_NativeRtl_lastFrequency(JNIEnv*,jclass){return frequency;}
JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_NativeRtl_liveDevices(JNIEnv*,jclass){return live;}
}
