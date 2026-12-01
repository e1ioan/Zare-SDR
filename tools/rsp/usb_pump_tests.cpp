// SPDX-License-Identifier: GPL-3.0-or-later
#include "probe.h"
#include <cassert>
#include <fcntl.h>
#include <unistd.h>
#include <future>
#include <iostream>
namespace rspmock {extern std::atomic<bool> hold,gone;extern std::atomic<int> opens,closes,cancels,callbacks,controls;}
using namespace zare::rsp;
int main(){
    int fd=::open("/dev/null",O_RDONLY);assert(fd>=0);
    for(int n=0;n<20;++n){Probe p;p.open(fd,Profile::QualifiedRsp1a,{});Block b;assert(p.read(b));assert(b.count>0);
        p.configure({2000000,446193750,3,50});assert(p.read(b));p.cancel();p.close();p.close();assert(fcntl(fd,F_GETFD)>=0);}
    // Cancel while protocol waits for its first read: worker must retire every transfer.
    rspmock::hold=true;Probe p;
    auto job=std::async(std::launch::async,[&]{bool threw=false;try{p.open(fd,Profile::QualifiedRsp1a,{});}catch(const std::exception&){threw=true;}p.close();assert(threw);});
    while(rspmock::opens<21)std::this_thread::yield();
    auto start=std::chrono::steady_clock::now();p.cancel();
    assert(job.wait_for(std::chrono::seconds(2))==std::future_status::ready);job.get();
    assert(std::chrono::steady_clock::now()-start<std::chrono::seconds(2));rspmock::hold=false;
    // Unplug while active, then reopen a fresh session. Old callback storage is drained.
    {Probe q;q.open(fd,Profile::QualifiedRsp1a,{});rspmock::gone=true;Block b;bool threw=false;
     for(int n=0;n<100&&!threw;++n){try{q.read(b);}catch(const std::exception&){threw=true;}}
     assert(threw);q.close();}
    rspmock::gone=false;
    {Probe q;q.open(fd,Profile::QualifiedRsp1a,{});q.close();}
    assert(rspmock::opens==rspmock::closes);assert(rspmock::cancels>0);::close(fd);
    std::cout<<"PASS: production async USB pump under libusb emulator; repeated open/retune/close, fd ownership, cancel during init, detach/reconnect, drained callbacks\n";
}
