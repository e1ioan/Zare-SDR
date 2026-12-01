#pragma once
#include "wfm.h"
#include "nfm.h"
#include "am.h"
#include <memory>

namespace sdr {
// Mode dispatch is independent of Android, source type and playback. The same
// fixed-rate PCM contract serves live/replay and future recorder/decoder hosts.
class ReceiverDsp {
    int rate,mode=0,width=12500;
    std::unique_ptr<WfmDemodulator> wfm;
    std::unique_ptr<NfmDemodulator> nfm;
    std::unique_ptr<AmDemodulator> am;
public:
    explicit ReceiverDsp(int sampleRate):rate(sampleRate),wfm(std::make_unique<WfmDemodulator>(sampleRate)) {}
    bool configure(int nextMode,int bandwidth,float squelch,bool agc=true) {
        if(nextMode<0 || nextMode>4) throw std::invalid_argument("Unsupported mode");
        if(nextMode>=3) {if(bandwidth!=2400 && bandwidth!=2800 && bandwidth!=3200) throw std::invalid_argument("Unsupported SSB bandwidth");}
        else if(nextMode==2) {if(bandwidth!=6000 && bandwidth!=10000 && bandwidth!=16000) throw std::invalid_argument("Unsupported AM bandwidth");}
        else if(bandwidth!=12500 && bandwidth!=25000) throw std::invalid_argument("Unsupported NFM bandwidth");
        if(!std::isfinite(squelch) || (squelch!=-120 && (squelch< -100 || squelch> -20))) throw std::invalid_argument("Invalid squelch");
        bool changed=nextMode!=mode || (nextMode!=0 && bandwidth!=width);
        if(changed) {
            if(nextMode==0) {wfm=std::make_unique<WfmDemodulator>(rate);nfm.reset();am.reset();}
            else if(nextMode==1) {nfm=std::make_unique<NfmDemodulator>(rate,bandwidth);wfm.reset();am.reset();}
            else {am=std::make_unique<AmDemodulator>(rate,bandwidth,nextMode==3?1:nextMode==4?-1:0);wfm.reset();nfm.reset();}
            mode=nextMode;width=bandwidth;
        }
        if(nfm) nfm->setSquelch(squelch);
        if(am) {am->setSquelch(squelch);am->setAgc(agc);}
        return changed;
    }
    bool tune(int offset) {return mode==0?wfm->tune(offset):mode==1?nfm->tune(offset):am->tune(offset);}
    void discontinuity() {if(mode==0) wfm->discontinuity();else if(mode==1) nfm->discontinuity();else am->discontinuity();}
    void process(const uint8_t* iq,int count,std::vector<float>& pcm,std::vector<float>* mpx=nullptr) {
        if(mode==0) wfm->process(iq,count,pcm,mpx);
        else {if(mpx)mpx->clear();if(mode==1) nfm->process(iq,count,pcm);else am->process(iq,count,pcm);}
    }
    void applyPlaybackSquelch(std::vector<float>& pcm) {if(mode==1) nfm->applyPlaybackSquelch(pcm);else if(mode>=2) am->applyPlaybackSquelch(pcm);}
    float levelDbfs() const {return mode==1?nfm->levelDbfs():mode>=2?am->levelDbfs():-140;}
    bool squelchOpen() const {return mode==0 || (mode==1?nfm->squelchOpen():am->squelchOpen());}
};
}

namespace sdr {using FmReceiver=ReceiverDsp;} // source compatibility for existing host regressions
