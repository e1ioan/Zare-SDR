#!/usr/bin/env python3
"""Pinned DMR extraction extension: MS and slot-specific direct voice bursts."""
from pathlib import Path

def apply(root):
    out=Path(root)/'native/vendor/dsdcc-dmr'
    p=out/'dsd_sync.h';s=p.read_text().replace('        SyncProVoiceEAInv\n','        SyncProVoiceEAInv,\n        SyncDMRDirectData1, SyncDMRDirectVoice1,\n        SyncDMRDirectData2, SyncDMRDirectVoice2\n').replace('m_patterns = 27','m_patterns = 31');p.write_text(s)
    p=out/'dsd_sync.cpp';s=p.read_text().replace('[27][','[31][')
    # ETSI slot-specific sync words, encoded independently by pinned MMDVM tests.
    values=['F7FDD5DDFD55', '5D577F7757FF', 'D7557F5FF7F5', '7DFFD5F55D5F']
    rows=[]
    for word in values:
        value=int(word.replace(' ',''),16)
        dibits=[0]*8+[(value>>shift)&3 for shift in range(46,-1,-2)]
        assert all(x in (1,3) for x in dibits[8:])
        rows.append('    {'+', '.join(map(str,dibits))+'}')
    marker='  // 26: SyncProVoiceEAInv\n};'
    assert s.count(marker)==1
    s=s.replace(marker,', // 26: SyncProVoiceEAInv\n'+',\n'.join(rows)+'\n};')
    marker='    {32, 2}, // 26: SyncProVoiceEAInv\n};'
    assert s.count(marker)==1
    s=s.replace(marker,'    {32, 2}, // 26: SyncProVoiceEAInv\n    {24, 0}, {24, 0}, {24, 0}, {24, 0}\n};')
    p.write_text(s)
    p=out/'dsd_decoder.h';s=p.read_text().replace('    DSDStationType getStationType() const', '    int getDMRDirectSlot() const { return m_dmrDirectSlot; }\n    void resetDMRVoiceContexts() { m_dsdDMR.resetVoiceContexts(); }\n    DSDStationType getStationType() const').replace('    DSDStationType m_stationType;', '    DSDStationType m_stationType;\n    int m_dmrDirectSlot=0;');p.write_text(s)
    p=out/'dsd_decoder.cpp';s=p.read_text()
    # Every recognized DMR form assigns direct slot provenance explicitly.
    s=s.replace('m_dmrBurstType = DSDDMR::DSDDMRBaseStation;', 'm_dmrBurstType = DSDDMR::DSDDMRBaseStation;\n                m_dmrDirectSlot=0;')
    s=s.replace('m_dmrBurstType = DSDDMR::DSDDMRMobileStation;', 'm_dmrBurstType = DSDDMR::DSDDMRMobileStation;\n                m_dmrDirectSlot=0;')
    marker='        if (m_opts.frame_dmr == 1)\n        {'
    assert s.count(marker)==1
    extra='''
            const bool directV1=syncEngine.isMatching(DSDSync::SyncDMRDirectVoice1);
            const bool directV2=syncEngine.isMatching(DSDSync::SyncDMRDirectVoice2);
            const bool directD1=syncEngine.isMatching(DSDSync::SyncDMRDirectData1);
            const bool directD2=syncEngine.isMatching(DSDSync::SyncDMRDirectData2);
            if(directV1 || directV2 || directD1 || directD2) {
                m_state.carrier=1;m_dsdSymbol.setFSK(4);
                m_stationType=DSDMobileStation;m_dmrBurstType=DSDDMR::DSDDMRMobileStation;
                m_dmrDirectSlot=(directV1 || directD1)?1:2;
                m_lastSyncType=(directV1 || directV2)?DSDSyncDMRVoiceMS:DSDSyncDMRDataMS;
                m_mbeRate=(directV1 || directV2)?DSDMBERate3600x2450:DSDMBERateNone;
                return (int)m_lastSyncType;
            }
'''
    s=s.replace(marker,marker+extra)
    s=s.replace('if (sample == 0)', 'if (sample == 0 && m_fsmState != DSDprocessDMRSkipMS)')
    p.write_text(s)
    p=out/'doublebuffer.h';s=p.read_text().replace('    T* getBack(unsigned int shift = 0)', '''    void setBack(unsigned int shift, T value) {
        const unsigned int index=(m_index+m_size-shift)%m_size;
        m_buffer[index]=value;m_buffer[index+m_size]=value;
    }

    T* getBack(unsigned int shift = 0)''');p.write_text(s)
    p=out/'dsd_symbol.h';s=p.read_text().replace('    unsigned char *getDibitBack(', '    void resliceRecentDibits(unsigned int count);\n    unsigned char *getDibitBack(').replace('    DoubleBuffer<unsigned char> m_binSymbolBuffer;', '    DoubleBuffer<int> m_rawSymbolBuffer;\n    DoubleBuffer<unsigned char> m_binSymbolBuffer;');p.write_text(s)
    p=out/'dsd_symbol.cpp';s=p.read_text().replace('m_binSymbolBuffer(1024),', 'm_rawSymbolBuffer(1024),\n        m_binSymbolBuffer(1024),').replace('    m_binSymbolBuffer.push(binSymbol);','    m_rawSymbolBuffer.push(m_symbol);\n    m_binSymbolBuffer.push(binSymbol);')
    marker='void DSDSymbol::digitizeIntoBinaryBuffer()'
    s=s.replace(marker, '''void DSDSymbol::resliceRecentDibits(unsigned int count) {
    if(count>1024)return;
    const auto* raw=m_rawSymbolBuffer.getBack(count);
    for(unsigned int n=0;n<count;++n)m_binSymbolBuffer.setBack(count-n,digitize(raw[n]));
}

'''+marker);p.write_text(s)
    p=out/'dmr.h';s=p.read_text().replace('int contextColor = -1, embPrivacy = -1, lastPI = -1;', 'int contextColor = -1, embPrivacy = -1, lastPI = -1;\n        int inputKind=0; // 0 repeater, 1 MS (slot unknown), 2 slot-specific direct\n        bool slotKnown=true;')
    s=s.replace('    void processDataFirstHalfMS();', '    void processDataFirstHalfMS();\n    void selectMobileSlot();')
    p.write_text(s)
    p=out/'dmr.cpp';s=p.read_text()
    marker='void DSDDMR::initDataMS()'
    i=s.index(marker)
    helper='''void DSDDMR::selectMobileSlot() {
    m_dsdDecoder->m_dsdSymbol.setNoSignal(false);
    const int direct=m_dsdDecoder->getDMRDirectSlot();
    m_slot=direct==2?DSDDMRSlot2:DSDDMRSlot1;
    m_slotText=m_slot==DSDDMRSlot1?m_dsdDecoder->m_state.slot0light:m_dsdDecoder->m_state.slot1light;
    for(auto& info:m_info) {info.inputKind=direct?2:1;info.slotKnown=direct!=0;}
}

'''
    s=s[:i]+helper+s[i:]
    s=s.replace('    m_burstType = DSDDMRBaseStation;', '    m_burstType = DSDDMRBaseStation;\n    for(auto& info:m_info) {info.inputKind=0;info.slotKnown=true;}')
    s=s.replace('    m_burstType = DSDDMRMobileStation;', '    m_burstType = DSDDMRMobileStation;\n    selectMobileSlot();')
    # MS histories contain no CACH prefix; virtual symbol indices still reserve it.
    start=s.index('void DSDDMR::processDataFirstHalfMS()');end=s.index('void DSDDMR::processVoiceFirstHalf(',start)
    part=s[start:end].replace('dibit_p[m_symbolIndex]', 'dibit_p[m_symbolIndex-12]').replace('    unsigned char *dibit_p =', '    m_dsdDecoder->m_dsdSymbol.resliceRecentDibits(79);\n    unsigned char *dibit_p =');s=s[:start]+part+s[end:]
    start=s.index('void DSDDMR::processVoiceFirstHalfMS()');end=s.index('void DSDDMR::processDataDibit',start)
    part=s[start:end].replace('dibit_p[m_symbolIndex]', 'dibit_p[m_symbolIndex-12]').replace('    unsigned char *dibit_p =', '    m_dsdDecoder->m_dsdSymbol.resliceRecentDibits(79);\n    unsigned char *dibit_p =')
    part=part.replace('    for (m_symbolIndex', '''    auto& info=m_info[m_slot];++info.superframe;info.valid=false;info.privacy=-1;
    info.embPrivacy=-1;info.lastPI=-1;info.auxiliary=false;
    for (m_symbolIndex''')
    a=part.index('    // only one slot in MS');part=part[:a]+'''    // A single MS stream has no CACH. Only a slot-specific sync proves TS1/TS2.
    memcpy(&m_slotText[4], "VOX", 3);
    if(m_slot==DSDDMRSlot1) {
        m_voice1FrameCount=0;m_dsdDecoder->m_voice1On=true;
        m_voice1EmbSig_dibitsIndex=0;m_voice1EmbSig_OK=true;
    } else {
        m_voice2FrameCount=0;m_dsdDecoder->m_voice2On=true;
        m_voice2EmbSig_dibitsIndex=0;m_voice2EmbSig_OK=true;
    }
}

'''
    s=s[:start]+part+s[end:]
    # BS classification belongs to its checked CACH slot, not preceding MS state.
    s=s.replace('auto& info=m_info[m_slot];\n            ++info.superframe;', 'auto& info=m_info[m_slot];\n            info.inputKind=0;info.slotKnown=true;\n            ++info.superframe;')
    start=s.index('void DSDDMR::processVoiceMS()');end=s.index('void DSDDMR::processSkipMS()',start)
    part=s[start:end].replace('        m_voice1FrameCount++;','        auto& count=m_slot==DSDDMRSlot1?m_voice1FrameCount:m_voice2FrameCount;\n        ++count;').replace('m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN','count < DMR_VOX_SUPERFRAME_LEN').replace('            m_dsdDecoder->m_voice1On = false;', '            if(m_slot==DSDDMRSlot1)m_dsdDecoder->m_voice1On=false;\n            else m_dsdDecoder->m_voice2On=false;')
    part=part.replace('m_dsdDecoder->resetFrameSync(); // back to sync', 'm_dsdDecoder->m_dsdSymbol.setNoSignal(true);\n            m_dsdDecoder->m_fsmState=DSDDecoder::DSDprocessDMRSkipMS; // protect levels in final quiet slot')
    s=s[:start]+part+s[end:]
    start=s.index('void DSDDMR::processSkipMS()');end=s.index('void DSDDMR::processDataFirstHalf(',start)
    part=s[start:end].replace('m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoiceMS;', '''if((m_slot==DSDDMRSlot1?m_voice1FrameCount:m_voice2FrameCount)>=DMR_VOX_SUPERFRAME_LEN)
            m_dsdDecoder->resetFrameSync();
        else m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoiceMS;''')
    s=s[:start]+part+s[end:];p.write_text(s)

if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
