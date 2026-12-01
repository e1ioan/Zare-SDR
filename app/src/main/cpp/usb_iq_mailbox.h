#pragma once
#include <array>
#include <mutex>
#include <condition_variable>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <algorithm>

// Bounded live mailbox. Only software queue loss is counted; not USB/RF loss.
// pop copies into caller-owned native storage, so no Java/GC work holds its lock.
class UsbIqMailbox {
public:
    static constexpr size_t bytes=32768,capacity=8,fields=14;
    using Buffer=std::array<unsigned char,bytes>;
    using Info=std::array<int64_t,fields>;
private:
    struct Block {Buffer data;int64_t first=0;size_t count=0;};
    std::array<Block,capacity> buffers;
    std::mutex mutex;
    std::condition_variable changed;
    size_t head=0,size=0,highWater=0;
    bool closing=false,done=false;
    int error=0;
    int64_t next=0,callbacks=0,popped=0,dropped=0,droppedComplex=0,minBytes=0,maxBytes=0,empty=0,invalidBytes=0;
    int64_t lastRead=0,lastCallback=0,maxReadGap=0,maxCallbackGap=0,maxLockWait=0;
    static int64_t now(){return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();}
    Info info(int64_t first)const{return {first,callbacks,popped,dropped,static_cast<int64_t>(highWater),static_cast<int64_t>(size),maxReadGap,maxLockWait,maxCallbackGap,droppedComplex,minBytes,maxBytes,empty,invalidBytes};}
public:
    bool push(const unsigned char* data,size_t count) {
        const auto started=now();
        std::lock_guard<std::mutex> guard(mutex);
        const auto entered=now();maxLockWait=std::max(maxLockWait,entered-started);
        if(closing || error)return false;
        if(count>bytes || count%2){error=-1001;invalidBytes=count;changed.notify_all();return false;}
        if(count==0){empty++;return true;}
        if(lastCallback)maxCallbackGap=std::max(maxCallbackGap,started-lastCallback);
        lastCallback=started;callbacks++;minBytes=minBytes?std::min(minBytes,static_cast<int64_t>(count)):count;maxBytes=std::max(maxBytes,static_cast<int64_t>(count));
        if(size==capacity){droppedComplex+=buffers[head].count/2;head=(head+1)%capacity;size--;dropped++;}
        auto& block=buffers[(head+size)%capacity];block.first=next;block.count=count;next+=count/2;
        std::memcpy(block.data.data(),data,count);size++;
        highWater=std::max(highWater,size);changed.notify_all();return true;
    }
    int pop(Buffer& output,Info& values,int timeoutMs=250) {
        std::unique_lock<std::mutex> guard(mutex);
        const auto entered=now();if(lastRead)maxReadGap=std::max(maxReadGap,entered-lastRead);lastRead=entered;
        changed.wait_for(guard,std::chrono::milliseconds(timeoutMs),[&]{return size || done || error || closing;});
        if(error){values=info(-1);return error;}
        if(!size){values=info(-1);return (done || closing)?-1:0;}
        const auto& block=buffers[head];std::memcpy(output.data(),block.data.data(),block.count);auto first=block.first;auto count=block.count;
        head=(head+1)%capacity;size--;popped++;values=info(first);return count;
    }
    Info snapshot(){std::lock_guard<std::mutex> guard(mutex);return info(-1);}
    void requestClose(){std::lock_guard<std::mutex> guard(mutex);closing=true;changed.notify_all();}
    void complete(int result){std::lock_guard<std::mutex> guard(mutex);if(!closing && !error)error=result<0?result:-1;done=true;changed.notify_all();}
    bool isDone(){std::lock_guard<std::mutex> guard(mutex);return done;}
    void waitDone(){std::unique_lock<std::mutex> guard(mutex);changed.wait_for(guard,std::chrono::milliseconds(10),[&]{return done;});}
};
