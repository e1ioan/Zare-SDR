#include "../../main/cpp/usb_iq_mailbox.h"
#include <cassert>
#include <thread>
#include <atomic>
#include <iostream>
int main(){
    {UsbIqMailbox q;UsbIqMailbox::Buffer input{},held{},out{};UsbIqMailbox::Info info;
     for(int i=0;i<8;i++){input.fill(i);assert(q.push(input.data(),input.size()));}
     assert(q.pop(held,info,0)==32768 && info[0]==0);
     for(int i=8;i<108;i++){input.fill(i);assert(q.push(input.data(),input.size()));}
     assert(held.front()==0 && held.back()==0); // JVM-like pause holds only a private copy.
     assert(q.pop(out,info,0)==32768 && info[0]==100*16384 && out[0]==100);
     assert(info[3]==99 && info[4]==8);assert(q.push(input.data(),input.size()));
    }
    {UsbIqMailbox q;UsbIqMailbox::Buffer b{};UsbIqMailbox::Info info;
     assert(!q.push(b.data(),3));assert(q.pop(b,info,0)==-1001);}
    {UsbIqMailbox q;UsbIqMailbox::Buffer b{};UsbIqMailbox::Info info;
     q.complete(-7);assert(q.pop(b,info,0)==-7);}
    {UsbIqMailbox q;UsbIqMailbox::Buffer b{};UsbIqMailbox::Info info;
     assert(q.push(b.data(),0));for(int i=0;i<10;i++)assert(q.push(b.data(),1024));
     assert(q.pop(b,info,0)==1024 && info[0]==1024 && info[3]==2 && info[9]==1024);
     assert(info[10]==1024 && info[11]==1024 && info[12]==1);
    }
    {UsbIqMailbox q;std::atomic<bool> started{false};
     std::thread consumer([&]{UsbIqMailbox::Buffer b{};UsbIqMailbox::Info info;started=true;assert(q.pop(b,info,1000)==-1);});
     while(!started)std::this_thread::yield();q.requestClose();consumer.join();}
    {UsbIqMailbox q;std::atomic<bool> producerDone{false};
     std::thread producer([&]{UsbIqMailbox::Buffer b;for(int i=0;i<2000;i++){b.fill(i&255);assert(q.push(b.data(),b.size()));}producerDone=true;});
     int64_t next=0,missing=0;UsbIqMailbox::Buffer b{};UsbIqMailbox::Info info;
     while(true){int n=q.pop(b,info,1);assert(n>=0);
      if(n){assert(info[0]>=next);missing+=info[0]-next;next=info[0]+16384;
       assert(b[0]==((info[0]/16384)&255) && b.back()==b[0]);}
      else if(producerDone && q.snapshot()[5]==0)break;
     }producer.join();auto s=q.snapshot();assert(s[1]==2000 && s[2]+s[3]+s[5]==2000 && missing==s[3]*16384 && s[4]<=8);
    }
    std::cout<<"PASS USB mailbox: bounded eviction, exact indices/counts, copied-buffer ownership, malformed/fatal/close, concurrent producer\n";
}
