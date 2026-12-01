#!/usr/bin/env python3
"""Deterministic continuation of the pinned DMR extraction: bounded typed auxiliary LC."""
from pathlib import Path

def apply(root):
    out=Path(root)/'native/vendor/dsdcc-dmr'
    p=out/'dmr.h';s=p.read_text()
    s=s.replace('unsigned int generation = 0, superframe = 0;', 'unsigned int generation = 0, superframe = 0, voiceGeneration = 0, voiceSuperframe = 0;\n        int contextColor = -1, embPrivacy = -1, lastPI = -1;\n        bool contextValid = false, auxiliary = false;')
    s=s.replace('    static void unpackVoice', '''    void resetVoiceContexts() {
        for(auto& info:m_info) { info.valid=false;info.contextValid=false;info.privacy=-1;info.protectedLc=false; }
    }
    static void unpackVoice''')
    p.write_text(s)
    p=out/'dmr.cpp';s=p.read_text()
    old='            info.protectedLc=false;\n        }\n        processVoiceDibit'
    assert s.count(old)==1
    s=s.replace(old, '            info.embPrivacy=-1;info.lastPI=-1;info.auxiliary=false; // this superframe must validate its own EMB/LC\n        }\n        processVoiceDibit')
    s=s.replace('        m_info[m_slot].valid=false;\n        m_info[m_slot].privacy=-1;', '        m_info[m_slot].valid=false;\n        m_info[m_slot].contextValid=false; // data/header/terminator is a call boundary\n        m_info[m_slot].privacy=-1;')
    s=s.replace('            info.colorCode = m_colorCode;\n            info.privacy = (embBits[4] || info.protectedLc) ? 1 : 0;', '''            if(info.contextValid && info.contextColor!=m_colorCode)info.contextValid=false;
            info.colorCode = m_colorCode;
            // PI is sticky within a superframe; the last validated SO is sticky
            // across auxiliary LC. Auxiliary payload byte 2 is NOT service options.
            if(embBits[4])info.embPrivacy=1;
            else if(info.embPrivacy<0)info.embPrivacy=0;
            info.lastPI=embBits[4];
            info.privacy = ((info.auxiliary ? info.embPrivacy : info.lastPI)==1 || info.protectedLc) ? 1 : 0;''')
    s=s.replace('m_info[m_slot].valid=false;', 'm_info[m_slot].valid=false; m_info[m_slot].contextValid=false;')
    old='''                // Only validated ETSI standard group/private voice LC is supported.
                // Manufacturer-specific and protected LC content remain unsupported.
                // Service-options privacy is separate and muted by default.
                info.valid = bytes[1]==0 && !(bytes[0]&0x80) && (flco==0 || flco==3);
                info.protectedLc = (bytes[2]&0x40)!=0;
                info.privacy = info.protectedLc ? 1 : info.privacy;
                
                info.group=flco==0;
                info.source=(bytes[6]<<16)|(bytes[7]<<8)|bytes[8];
                info.target=(bytes[3]<<16)|(bytes[4]<<8)|bytes[5];'''
    assert s.count(old)==1
    new='''                const bool standard=bytes[1]==0 && !(bytes[0]&0x80);
                const bool voice=standard && (flco==0 || flco==3);
                const bool auxiliary=standard && flco>=4 && flco<=8;
                if(voice) {
                    info.valid=true;info.contextValid=true;info.auxiliary=false;
                    info.voiceSuperframe=info.superframe;info.contextColor=info.colorCode;
                    ++info.voiceGeneration;
                    info.protectedLc=(bytes[2]&0x40)!=0;
                    info.privacy=(info.protectedLc || info.lastPI==1) ? 1 :
                        (info.lastPI==0 ? 0 : -1);
                    info.group=flco==0;
                    info.source=(bytes[6]<<16)|(bytes[7]<<8)|bytes[8];
                    info.target=(bytes[3]<<16)|(bytes[4]<<8)|bytes[5];
                } else if(auxiliary && info.contextValid &&
                          info.superframe-info.voiceSuperframe<=6 &&
                          info.contextColor==info.colorCode && info.embPrivacy>=0) {
                    // ETSI TS102361-2 5.2.1.2: alias/GPS may replace voice LC.
                    // A checksum-valid auxiliary block can continue, never establish
                    // or renew, a recently validated same-color call.
                    info.valid=true;info.auxiliary=true;
                    info.privacy=(info.protectedLc || info.embPrivacy==1) ? 1 : 0;
                } else {
                    info.valid=false;info.contextValid=false;
                }'''
    s=s.replace(old,new)
    s=s.replace('if (m_slot < DSDDMRSlotUndefined) m_info[m_slot].valid=false; m_info[m_slot].contextValid=false;',
                'if (m_slot < DSDDMRSlotUndefined) { m_info[m_slot].valid=false; m_info[m_slot].contextValid=false; }')
    p.write_text(s)
    p=out/'dsd_decoder.cpp';s=p.read_text()
    s=s.replace('resetFrameSync(); // go back searching', 'm_dsdDMR.resetVoiceContexts();\n                resetFrameSync(); // go back searching')
    s=s.replace('resetFrameSync();\n                m_squelchTimeoutCount = 0;', 'm_dsdDMR.resetVoiceContexts();\n                resetFrameSync();\n                m_squelchTimeoutCount = 0;')
    p.write_text(s)

if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
