#include <atomic>
#include <cassert>
#include "../app/src/main/cpp/rtl_usb_jni.cpp"
static std::atomic<bool> running{false},cancelled{false};
extern "C" {
int rtlsdr_open_android_fd(rtlsdr_dev_t**,int){return -1;}
int rtlsdr_set_sample_rate(rtlsdr_dev_t*,uint32_t){return 0;}
int rtlsdr_set_center_freq(rtlsdr_dev_t*,uint32_t){return 0;}
int rtlsdr_set_tuner_gain_mode(rtlsdr_dev_t*,int){return 0;}
int rtlsdr_set_agc_mode(rtlsdr_dev_t*,int){return 0;}
int rtlsdr_set_tuner_gain(rtlsdr_dev_t*,int){return 0;}
int rtlsdr_get_tuner_gains(rtlsdr_dev_t*,int*){return 0;}
int rtlsdr_reset_buffer(rtlsdr_dev_t*){return 0;}
int rtlsdr_close(rtlsdr_dev_t*){return 0;}
int rtlsdr_cancel_async(rtlsdr_dev_t*){if(!running)return -2;cancelled=true;return 0;}
int rtlsdr_read_async(rtlsdr_dev_t*,rtlsdr_read_async_cb_t cb,void* ctx,uint32_t,uint32_t){
 std::this_thread::sleep_for(std::chrono::milliseconds(20));running=true;
 unsigned char bytes[32768]={};unsigned char sequence=0;
 while(!cancelled){bytes[0]=sequence++;cb(bytes,sizeof(bytes),ctx);std::this_thread::sleep_for(std::chrono::milliseconds(1));}
 running=false;return 0;
}
}
int main(){
 {UsbStream s(nullptr);} // Stop before read_async starts must still cancel/join.
 running=false;cancelled=false;
 {UsbStream s(nullptr);
  std::unique_lock<std::mutex> lock(s.mutex);
  bool ready=s.changed.wait_for(lock,std::chrono::seconds(2),[&]{return s.error!=0;});
  assert(ready && s.error==-1000 && s.size==8);
  for(size_t i=0;i<8;i++)assert(s.buffers[i][0]==i);
 }
}
