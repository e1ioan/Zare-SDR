#!/usr/bin/env python3
"""Reproducible DSDcc data-burst/AMBE-ordinal hooks. No crypto in vendor parser."""
from pathlib import Path

def apply(root):
    root=Path(root)
    if (root/'native/vendor/dsdcc-dmr').exists(): root=root/'native/vendor/dsdcc-dmr'
    p=root/'dmr.h';s=p.read_text()
    s=s.replace('    void resetVoiceContexts() {', '''    struct DataBurst {
        unsigned generation=0;
        unsigned char bits[196]={};
        int slot=-1,color=-1,type=-1,inputKind=-1;
    };
    const DataBurst& dataBurst() const { return m_dataBurst; }
    int voiceOrdinal(int slot) const { return m_voiceOrdinal[slot]; }
    void resetVoiceContexts() {''')
    s=s.replace('    unsigned char m_rawLc[128] = {};','''    DataBurst m_dataBurst;
    unsigned char m_dataBits[196]={};
    int m_validDataType=-1;
    int m_voiceOrdinal[2]={-1,-1};
    unsigned char m_rawLc[128] = {};''')
    p.write_text(s)
    p=root/'dmr.cpp';s=p.read_text()
    s=s.replace('    // data first half\n','    // data first half\n',1)
    start=s.index('void DSDDMR::processDataDibit(');end=s.index('void DSDDMR::processVoiceDibit(',start)
    part=s[start:end]
    part=part.replace('        // TODO\n        return;', '''        const int bit=2*(m_symbolIndex-12);
        m_dataBits[bit]=(dibit>>1)&1;m_dataBits[bit+1]=dibit&1;
        return;''',1)
    last=part.rfind('        // TODO\n        return;')
    assert last>=0
    part=part[:last]+part[last:].replace('        // TODO\n        return;', '''        const int bit=98+2*(m_symbolIndex-95);
        m_dataBits[bit]=(dibit>>1)&1;m_dataBits[bit+1]=dibit&1;
        if(m_symbolIndex==143) {
            ++m_dataBurst.generation;
            m_dataBurst.slot=m_slot<DSDDMRSlotUndefined?int(m_slot):-1;
            m_dataBurst.type=m_validDataType;m_dataBurst.color=m_colorCode;
            m_dataBurst.inputKind=m_slot<DSDDMRSlotUndefined?m_info[m_slot].inputKind:-1;
            memcpy(m_dataBurst.bits,m_dataBits,196);
        }
        return;''',1)
    s=s[:start]+part+s[end:]
    s=s.replace('void DSDDMR::processSlotTypePDU()\n{','void DSDDMR::processSlotTypePDU()\n{\n    m_validDataType=-1;')
    s=s.replace('        if (dataType >= DMR_TYPES_COUNT)','        m_validDataType=dataType;\n        if (dataType >= DMR_TYPES_COUNT)')
    # The sync lookback emits the first raw AMBE before the old count reset.
    s=s.replace('            ++info.superframe;','            ++info.superframe;\n            if(m_slot==DSDDMRSlot1)m_voice1FrameCount=0;else m_voice2FrameCount=0;')
    s=s.replace('    auto& info=m_info[m_slot];++info.superframe;', '    if(m_slot==DSDDMRSlot1)m_voice1FrameCount=0;else m_voice2FrameCount=0;\n    auto& info=m_info[m_slot];++info.superframe;')
    for slot in [1,2]:
        needle=f'                m_dsdDecoder->m_mbeDVReady{slot} = true;'
        # All three frame ready sites derive absolute ordinal from burst + symbol.
        s=s.replace(needle,f'                m_voiceOrdinal[{slot-1}]=int(m_voice{slot}FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));\n'+needle)
    p.write_text(s)
if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
