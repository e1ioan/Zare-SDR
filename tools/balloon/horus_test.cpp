#include "../../native/horus/horus_modem.h"
#include <fstream>
#include <iostream>
#include <cassert>
#include <limits>
#include <cstdlib>
#ifdef CHECK_ALLOCATIONS
static bool processing=false;
static bool tracking=false;
static int attempts=0, failAt=0, live=0;
extern "C" {
void* __real_malloc(size_t);
void* __real_calloc(size_t,size_t);
void* __real_realloc(void*,size_t);
void __real_free(void*);
void* __wrap_malloc(size_t n) {
    assert(!processing);
    if (tracking && ++attempts == failAt) return nullptr;
    void* p = __real_malloc(n);
    if (p && tracking) ++live;
    return p;
}
void* __wrap_calloc(size_t n,size_t s) {
    assert(!processing);
    if (tracking && ++attempts == failAt) return nullptr;
    void* p = __real_calloc(n,s);
    if (p && tracking) ++live;
    return p;
}
void __wrap_free(void* p) {
    if (p && tracking) --live;
    __real_free(p);
}
void* __wrap_realloc(void* p,size_t n) {assert(!processing);return __real_realloc(p,n);}
}
void* operator new(size_t n) {assert(!processing);if(auto p=__real_malloc(n))return p;throw std::bad_alloc();}
void* operator new[](size_t n) {return ::operator new(n);}
void operator delete(void* p) noexcept {__real_free(p);}
void operator delete[](void* p) noexcept {__real_free(p);}
void operator delete(void* p,size_t) noexcept {__real_free(p);}
void operator delete[](void* p,size_t) noexcept {__real_free(p);}

#endif
using namespace sdr::balloon;
int main(int argc,char**argv) {
#ifdef CHECK_ALLOCATIONS
 if (argc == 2 && std::string(argv[1]) == "--failed-opens") {
    const WenetConfig configuration{WenetProfile::Horus, 2000000, 0, 2000000};
    tracking = true;
    { HorusModem ok(configuration); }
    const int total = attempts;
    assert(total > 0 && live == 0);
    for (failAt = 1; failAt <= total; ++failAt) {
        attempts = 0;
        try { HorusModem unexpected(configuration); return 1; }
        catch (const std::bad_alloc&) { assert(live == 0); }
    }
    tracking = false;
    std::cout << "PASS " << total << " Horus initialization allocation failures" << std::endl;
    return 0;
 }
#endif
 if(argc!=5)return 2;
 HorusModem modem({WenetProfile::Horus,uint32_t(std::stoul(argv[1])),0,double(std::stoul(argv[1]))});
 std::ifstream in(argv[2],std::ios::binary);std::ofstream out(argv[3],std::ios::binary);
 std::array<std::complex<float>,16384> block{};uint64_t sample=0;WenetPacket p;
 while(in.read(reinterpret_cast<char*>(block.data()),sizeof(block)) || in.gcount()) {
  size_t n=in.gcount()/sizeof(block[0]);
#ifdef CHECK_ALLOCATIONS
  processing=true;
#endif
  modem.push(block.data(),n,sample);
#ifdef CHECK_ALLOCATIONS
  processing=false;
#endif
sample+=n;
  while(modem.pop(p))out.write(reinterpret_cast<char*>(p.bytes.data()),256);
 }

#ifdef CHECK_ALLOCATIONS
 processing=true;modem.gap(sample);processing=false;
#endif
 const auto gaps=modem.stats().gaps;
 block.fill({std::numeric_limits<float>::quiet_NaN(),0});
#ifdef CHECK_ALLOCATIONS
 processing=true;
#endif
 modem.push(block.data(),block.size(),sample);
#ifdef CHECK_ALLOCATIONS
 processing=false;
#endif
 assert(modem.stats().gaps>gaps);
 std::cout<<modem.stats().packets<<" packets\n";
 return 0;
}
