#include "horus_modem.h"
#include "../common/complex_rate_converter.h"
#include <cstring>
#include <vector>
extern "C" {
#include "symbols.h"
#include "vendor/horus_api.h"
}
namespace sdr::balloon {
namespace {
horus* openBinaryDemod() {
    auto* demod = horus_open_advanced_sample_rate(HORUS_MODE_BINARY_V1,100,-1,48000,8);
    if (!demod) throw std::bad_alloc();
    return demod;
}
}
struct HorusModem::Impl {
    WenetConfig config;
    rate_conversion::Converter<std::complex<float>> converter;
    std::unique_ptr<horus, decltype(&horus_close)> demod;
    std::vector<short> input;
    std::vector<char> ascii;
    size_t used=0;
    uint64_t next=0;
    std::complex<double> phase{1,0}, step, shift{1,0};
    WenetStats stats;
    std::array<WenetPacket,4> queue{};
    size_t head=0,count=0;
    explicit Impl(WenetConfig c):config(c),converter({c.inputRate,48000,1023,8000}),
        demod(openBinaryDemod(),horus_close),
        input(horus_get_max_demod_in(demod.get())*2),ascii(horus_get_max_ascii_out_len(demod.get())),
        step(std::polar(1.,-2*3.141592653589793*c.offsetHz/c.inputRate)) {
        if(!std::isfinite(c.offsetHz) || !std::isfinite(c.usableBandwidthHz) || c.inputRate>sdr::rate_conversion::maxClock ||
           std::abs(c.offsetHz)+8000>std::min(double(c.inputRate),c.usableBandwidthHz)/2)
            throw std::invalid_argument("Horus channel outside source bandwidth");
    }
};
HorusModem::HorusModem(WenetConfig c):impl_(std::make_unique<Impl>(c)) {}
HorusModem::~HorusModem()=default;
const WenetStats& HorusModem::stats() const {return impl_->stats;}
void HorusModem::gap(uint64_t next) {
    auto& s=*impl_;s.converter.reset();horus_reset(s.demod.get());s.used=s.head=s.count=0;
    s.next=next;s.phase=s.shift={1,0};++s.stats.gaps;s.stats.locked=false;
}
void HorusModem::push(const std::complex<float>* iq,size_t n,uint64_t first) {
    auto& s=*impl_;if(first!=s.next)gap(first);
    for(size_t i=0;i<n;++i) {
        ++s.next;
        if(!std::isfinite(iq[i].real()) || !std::isfinite(iq[i].imag())) {gap(s.next);continue;}
        auto tuned=iq[i]*std::complex<float>(s.phase);s.phase*=s.step;
        if((s.next&4095)==0)s.phase/=std::abs(s.phase);
        std::complex<float> x;
        if(!std::isfinite(tuned.real()) || !std::isfinite(tuned.imag())) {gap(s.next);continue;}
        if(!s.converter.push(tuned,x))continue;
        if(!std::isfinite(x.real()) || !std::isfinite(x.imag())) {gap(s.next);continue;}
        x*=std::complex<float>(s.shift);s.shift*=std::complex<double>(0,1);
        s.input[2*s.used]=short(std::clamp(double(x.real())*12000,-32767.,32767.));
        s.input[2*s.used+1]=short(std::clamp(double(x.imag())*12000,-32767.,32767.));
        if(++s.used!=horus_nin(s.demod.get()))continue;
        s.used=0;std::fill(s.ascii.begin(),s.ascii.end(),0);
        if(!horus_rx(s.demod.get(),s.ascii.data(),s.input.data(),1))continue;
        size_t len=strnlen(s.ascii.data(),s.ascii.size());
        if(len!=44 && len!=64) {++s.stats.invalidInput;continue;}
        WenetPacket p{};p.throughSample=s.next;p.bytes[255]=len/2;
        auto hex=[](char c)->int {if(c>='0'&&c<='9')return c-'0';if(c>='A'&&c<='F')return c-'A'+10;return -1;};
        bool valid=true;
        for(size_t j=0;j<len/2;++j){int a=hex(s.ascii[2*j]),b=hex(s.ascii[2*j+1]);if(a<0||b<0){valid=false;break;}p.bytes[j]=(a<<4)|b;}
        if(!valid)continue;
        ++s.stats.packets;s.stats.locked=true;
        if(s.count==s.queue.size())++s.stats.outputDrops;
        else {s.queue[(s.head+s.count)%s.queue.size()]=p;++s.count;}
    }
}
bool HorusModem::pop(WenetPacket& p) {auto& s=*impl_;if(!s.count)return false;p=s.queue[s.head];s.head=(s.head+1)%s.queue.size();--s.count;return true;}
}
