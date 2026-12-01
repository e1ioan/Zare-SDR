// SPDX-License-Identifier: GPL-3.0-or-later
// Test-only USB transport emulator. Never part of an Android library.
#include <libusb.h>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>
#include <set>
#include <thread>
#include <chrono>
#include <cassert>
struct libusb_context { std::mutex mutex; std::deque<libusb_transfer*> queue; std::set<libusb_transfer*> cancelled; uint32_t counter=0; };
struct libusb_device { int unused=0; };
struct libusb_device_handle { libusb_context* ctx; libusb_device dev; };
namespace rspmock { std::atomic<bool> hold{false}, gone{false}; std::atomic<int> opens{0}, closes{0}, cancels{0}, callbacks{0}, controls{0}; }
extern "C" {
int libusb_init_context(libusb_context** c,const libusb_init_option* opts,int n){assert(n==1&&opts[0].option==LIBUSB_OPTION_NO_DEVICE_DISCOVERY);*c=new libusb_context;return 0;}
int libusb_wrap_sys_device(libusb_context* c,intptr_t,libusb_device_handle** h){*h=new libusb_device_handle{c,{}};rspmock::opens++;return 0;}
libusb_device* libusb_get_device(libusb_device_handle* h){return &h->dev;}
int libusb_get_device_descriptor(libusb_device*,libusb_device_descriptor* d){
    *d={};d->idVendor=0x1df7;
    const char* model=std::getenv("ZARE_RSP_MOCK_MODEL");
    d->idProduct=model && std::strcmp(model,"RSP1B")==0 ? 0x3050 : 0x3000;
    d->bcdDevice=0x0300;return 0;
}
int libusb_get_active_config_descriptor(libusb_device*,libusb_config_descriptor** out){
    static libusb_endpoint_descriptor ep{};static libusb_interface_descriptor alt{};static libusb_interface iface{};
    ep.bEndpointAddress=0x81;ep.bmAttributes=LIBUSB_TRANSFER_TYPE_BULK;ep.wMaxPacketSize=512;
    alt.bInterfaceNumber=0;alt.bAlternateSetting=3;alt.bNumEndpoints=1;alt.endpoint=&ep;
    iface.num_altsetting=1;iface.altsetting=&alt;
    *out=new libusb_config_descriptor{};(*out)->bNumInterfaces=1;(*out)->interface=&iface;return 0;
}
void libusb_free_config_descriptor(libusb_config_descriptor* c){delete c;}
int libusb_control_transfer(libusb_device_handle*,uint8_t type,uint8_t request,uint16_t,uint16_t,unsigned char* b,uint16_t n,unsigned){
    assert(request!=0x47);rspmock::controls++;if(type&0x80)std::memset(b,0,n);return n;
}
int libusb_claim_interface(libusb_device_handle*,int i){assert(i==0);return 0;}
int libusb_set_interface_alt_setting(libusb_device_handle*,int i,int a){assert(i==0&&(a==3||a==0));return 0;}
libusb_transfer* libusb_alloc_transfer(int n){assert(n==0);return static_cast<libusb_transfer*>(std::calloc(1,sizeof(libusb_transfer)));}
void libusb_free_transfer(libusb_transfer* t){std::free(t);}
int libusb_submit_transfer(libusb_transfer* t){auto* c=t->dev_handle->ctx;std::lock_guard<std::mutex> l(c->mutex);c->queue.push_back(t);return 0;}
int libusb_cancel_transfer(libusb_transfer* t){auto*c=t->dev_handle->ctx;std::lock_guard<std::mutex>l(c->mutex);c->cancelled.insert(t);rspmock::cancels++;return 0;}
int libusb_handle_events_timeout_completed(libusb_context* c,timeval*,int*){
    libusb_transfer*t=nullptr;bool cancelled=false;
    {std::lock_guard<std::mutex>l(c->mutex);
     if(!c->queue.empty()&&(!rspmock::hold||!c->cancelled.empty())){
        t=c->queue.front();c->queue.pop_front();cancelled=c->cancelled.erase(t)!=0;
     }}
    if(!t){std::this_thread::sleep_for(std::chrono::milliseconds(1));return 0;}
    t->status=cancelled?LIBUSB_TRANSFER_CANCELLED:rspmock::gone?LIBUSB_TRANSFER_NO_DEVICE:LIBUSB_TRANSFER_COMPLETED;
    t->actual_length=t->status==LIBUSB_TRANSFER_COMPLETED?t->length:0;
    if(t->actual_length){
        std::memset(t->buffer,0,size_t(t->actual_length));
        for(int at=0;at<t->actual_length;at+=1024){for(int b=0;b<4;++b)t->buffer[at+b]=uint8_t(c->counter>>(b*8));c->counter+=252;}
    }
    rspmock::callbacks++;t->callback(t);std::this_thread::sleep_for(std::chrono::microseconds(100));return 0;
}
void libusb_interrupt_event_handler(libusb_context*){}
int libusb_bulk_transfer(libusb_device_handle*,unsigned char,unsigned char*,int,int* actual,unsigned){*actual=0;return LIBUSB_ERROR_TIMEOUT;}
int libusb_release_interface(libusb_device_handle*,int){return 0;}
void libusb_close(libusb_device_handle* h){rspmock::closes++;delete h;}
void libusb_exit(libusb_context* c){assert(c->queue.empty());delete c;}
}
