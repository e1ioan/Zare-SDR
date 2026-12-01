// SPDX-License-Identifier: GPL-3.0-or-later
// Framing/LDPC setup adapted from David Rowe's drs232_ldpc.c/wenet_ldpc.c,
// LGPL-2.1; see NOTICE.md for pinned provenance and local changes.
#include "wenet_modem.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>
extern "C" {
#include "vendor/mpdecode_core.h"
}
#include "vendor/H2064_516_sparse.h"
#include "vendor/wenet_scramble.h"
namespace sdr::balloon {
namespace {
constexpr double pi=3.14159265358979323846;
LDPC code() {
    LDPC p{};
    p.max_iter=10; p.dec_type=0; p.q_scale_factor=p.r_scale_factor=1;
    p.CodeLength=2580; p.NumberParityBits=516; p.NumberRowsHcols=2064;
    p.max_row_weight=12; p.max_col_weight=3; p.H_rows=H_rows; p.H_cols=H_cols;
    return p;
}
uint16_t crc16(const uint8_t* data,size_t count) {
    uint16_t crc=0xffff;
    for(size_t i=0;i<count;i++) {
        crc^=uint16_t(data[i])<<8;
        for(int j=0;j<8;j++) crc=uint16_t((crc<<1)^((crc&0x8000)?0x1021:0));
    }
    return crc;
}
uint64_t uniqueWord(WenetProfile p) {
    uint64_t word=0;
    for(uint8_t byte : {0xab,0xcd,0xef,0x01}) {
        if(p==WenetProfile::Classic) {
            word<<=1;
            for(int b=0;b<8;b++) word=(word<<1)|((byte>>b)&1);
            word=(word<<1)|1;
        } else word=(word<<8)|byte;
    }
    return word;
}
rate_conversion::Specification specification(WenetConfig c) {
    if(c.profile!=WenetProfile::Classic && c.profile!=WenetProfile::V2)
        throw std::invalid_argument("Unknown Wenet profile");
    if(!std::isfinite(c.offsetHz) || !std::isfinite(c.usableBandwidthHz) ||
        c.usableBandwidthHz<=0 || c.usableBandwidthHz>c.inputRate ||
        std::abs(c.offsetHz)+WenetModem::passband(c.profile)>c.usableBandwidthHz/2)
        throw std::invalid_argument("Wenet signal exceeds usable source bandwidth");
    return {c.inputRate,WenetModem::rate(c.profile),127,WenetModem::passband(c.profile)};
}
}
WenetFramer::WenetFramer(WenetProfile p):profile_(p),workspace_((1024*1024+sizeof(std::max_align_t)-1)/sizeof(std::max_align_t)) {}
void WenetFramer::reset() {shift_=0; seen_=0; collected_=0; collecting_=false;}
bool WenetFramer::push(float soft,WenetPacket& packet,WenetStats& stats) {
    if(!std::isfinite(soft)) {reset(); ++stats.invalidInput; return false;}
    if(!collecting_) {
        const int width=profile_==WenetProfile::Classic?40:32;
        shift_=((shift_<<1)|(soft<0))&((uint64_t(1)<<width)-1);
        seen_=std::min(seen_+1,size_t(width));
        if(seen_==size_t(width) && __builtin_popcountll(shift_^uniqueWord(profile_))<=(width==40?5:4)) {
            collecting_=true; collected_=0; ++stats.syncs;
        }
        return false;
    }
    symbols_[collected_++]=soft;
    if(collected_!=(profile_==WenetProfile::Classic?3230u:2584u)) return false;
    ++stats.candidates;
    const bool valid=decode(packet,stats);
    reset(); return valid;
}
bool WenetFramer::decode(WenetPacket& packet,WenetStats& stats) {
    for(size_t i=0;i<code_.size();i++) {
        code_[i]=profile_==WenetProfile::Classic ? symbols_[(i/8)*10+8-(i%8)] :
            symbols_[i]*scramble_code[i%(sizeof(scramble_code)/sizeof(scramble_code[0]))];
    }
    double energy=0;
    for(double value:code_) energy+=std::abs(value);
    if(energy<1e-12) {++stats.fecFailures; return false;}
    sd_to_llr(llr_.data(),code_.data(),2580);
    for(float& value:llr_) {
        if(!std::isfinite(value)) {++stats.fecFailures; return false;}
        value=std::clamp(value,-1000.f,1000.f); // bounds upstream fixed-point phi conversion
    }
    auto ldpc=code(); int parityCount=0;
    if(run_ldpc_decoder(&ldpc,bits_.data(),llr_.data(),&parityCount,workspace_.data(),workspace_.size()*sizeof(std::max_align_t))<0) {
        ++stats.fecFailures; return false;
    }
    // Upstream's iteration statistic describes an earlier iteration. Check the
    // actual final codeword, separately from the payload CRC.
    encode(&ldpc,bits_.data(),parity_.data());
    const bool fec=std::equal(parity_.begin(),parity_.end(),bits_.begin()+2064);
    std::array<uint8_t,258> bytes{};
    uint32_t corrected=0;
    for(size_t i=0;i<bits_.size();i++) {
        corrected+=(bits_[i]!=(code_[i]<0));
        if(i<2064) bytes[i/8]|=bits_[i]<<(7-i%8);
    }
    const bool crc=crc16(bytes.data(),256)==uint16_t(bytes[256]|uint16_t(bytes[257])<<8);
    if(!crc) { ++stats.crcFailures; return false; }
    if(!fec) ++stats.parityUnconverged;
    std::copy_n(bytes.begin(),256,packet.bytes.begin()); packet.correctedBits=corrected;
    ++stats.packets;
    if(corrected) {++stats.correctedPackets; stats.correctedBits+=corrected;}
    return true;
}
uint32_t WenetModem::rate(WenetProfile p) {return p==WenetProfile::Classic?1152000:960000;}
double WenetModem::passband(WenetProfile p) {return p==WenetProfile::Classic?210000:175000;}
WenetModem::WenetModem(WenetConfig c):config_(c),processingRate_(rate(c.profile)),
    converter_(specification(c)),
    fsk_(fsk_create_hbr(processingRate_,processingRate_/10,10,2,1200,400),fsk_destroy),
    framer_(c.profile),tuneStep_(std::polar(1.,-2*pi*c.offsetHz/c.inputRate)),
    shiftStep_(std::polar(1.,pi/2)) {
    if(!fsk_) throw std::bad_alloc();
    fsk_stats_normalise_eye(fsk_.get(),0);
    resetDsp();
}
void WenetModem::resetDsp() {
    converter_.reset(); framer_.reset(); inputCount_=0;
    tunePhase_=shiftPhase_={1,0}; havePacket_=false; stats_.locked=false;
    auto* f=fsk_.get(); fsk_clear_estimators(f);
    f->norm_rx_timing=0; f->ppm=0; f->EbNodB=0;
    f->nstash=4*f->Ts;
    std::memset(f->samp_old,0,sizeof(COMP)*f->nstash);
    std::memset(f->stats,0,sizeof(*f->stats));
    for(int i=0;i<2;i++) {f->phi_c[i]={1,0}; f->f_est[i]=0;}
}
void WenetModem::gap(uint64_t next) {
    ++stats_.gaps; resetDsp(); nextSample_=next; haveClock_=true;
    head_=size_=0; // pending outputs belong to the prior continuity epoch
}
void WenetModem::push(const std::complex<float>* iq,size_t count,uint64_t first) {
    if(closed_ || !count) return;
    if(!iq || count>UINT64_MAX-first) throw std::invalid_argument("Invalid Wenet IQ block");
    if(haveClock_ && first!=nextSample_) gap(first);
    nextSample_=first; haveClock_=true;
    for(size_t i=0;i<count;i++) {
        ++nextSample_;
        if(!std::isfinite(iq[i].real()) || !std::isfinite(iq[i].imag()) || std::abs(iq[i])>16.f) {
            ++stats_.invalidInput; gap(nextSample_); continue;
        }
        auto tuned=iq[i]*std::complex<float>(tunePhase_);
        tunePhase_*=tuneStep_;
        if((nextSample_&4095)==0) tunePhase_/=std::abs(tunePhase_);
        std::complex<float> sample;
        if(!converter_.push(tuned,sample)) continue;
        // Reference modem estimates positive frequencies; translate the centered
        // channel to Fs/4 AFTER filtering, without retuning the radio.
        sample*=std::complex<float>(shiftPhase_); shiftPhase_*=shiftStep_;
        input_[inputCount_++]={sample.real(),sample.imag()};
        if(inputCount_!=fsk_nin(fsk_.get())) continue;
        soft_.fill(0);
        fsk_demod_sd(fsk_.get(),soft_.data(),input_.data()); inputCount_=0;
        stats_.offsetEstimateHz=config_.offsetHz+(fsk_->f_est[0]+fsk_->f_est[1])/2-processingRate_/4.;
        stats_.ebNoEstimateDb=fsk_->EbNodB;
        for(float value:soft_) {
            WenetPacket packet{};
            if(framer_.push(value,packet,stats_)) {
                packet.throughSample=nextSample_; lastPacketSample_=nextSample_; havePacket_=true;
                if(size_==queue_.size()) ++stats_.outputDrops;
                else {queue_[(head_+size_)%queue_.size()]=packet; ++size_;}
            }
        }
        stats_.locked=havePacket_ && nextSample_-lastPacketSample_<config_.inputRate;
    }
}
bool WenetModem::pop(WenetPacket& packet) {
    if(!size_) return false;
    packet=queue_[head_]; head_=(head_+1)%queue_.size(); --size_; return true;
}
void WenetModem::finish() {
    if(closed_) return;
    stats_.eofDiscardedSamples=inputCount_; stats_.eofDiscardedSymbols=framer_.pendingSymbols();
    closed_=true; stats_.finished=true; stats_.locked=false;
}
void WenetModem::cancel() {closed_=true; head_=size_=0; stats_.locked=false;}
}
