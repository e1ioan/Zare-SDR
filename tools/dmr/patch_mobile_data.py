#!/usr/bin/env python3
"""Reproduce MS data-only sync level training; voice sampler unchanged."""
from pathlib import Path
def apply(root):
    r=Path(root)/'native/vendor/dsdcc-dmr'
    p=r/'dsd_symbol.h';s=p.read_text().replace('    void trainDmrSync(', '    void trainDmrDataLevels();\n    void trainDmrSync(');p.write_text(s)
    p=r/'dsd_symbol.cpp';s=p.read_text();at=s.index('void DSDSymbol::trainDmrSync(')
    s=s[:at]+'''// MS data bursts need four-level thresholds too. Train from the known
// +/-3 sync using the existing MS filter/clock; do not change voice sampling.
void DSDSymbol::trainDmrDataLevels() {
    const auto* symbols=m_rawSymbolBuffer.getBack(24);
    double hi=0,lo=0;int nh=0,nl=0;
    for(int i=0;i<24;++i) {if(symbols[i]>0){hi+=symbols[i];++nh;}else{lo+=symbols[i];++nl;}}
    if(nh<6 || nl<6)return;
    hi/=nh;lo/=nl;if(hi-lo<512)return;
    m_center=int((hi+lo)/2);m_umid=int(m_center+(hi-m_center)*2/3);
    m_lmid=int(m_center+(lo-m_center)*2/3);
}


'''+s[at:]
    s=s.replace('const bool trackDecisions = !repeater ||', 'const bool dataHold=m_dsdDecoder->m_fsmState==DSDDecoder::DSDprocessDMRdataMS;\n    const bool trackDecisions = !dataHold && (!repeater ||').replace('(m_dsdDecoder->m_fsmState == DSDDecoder::DSDLookForSync && !m_dmrSampler.trained());','(m_dsdDecoder->m_fsmState == DSDDecoder::DSDLookForSync && !m_dmrSampler.trained()));')
    p.write_text(s)
    p=r/'dmr.cpp';s=p.read_text().replace('void DSDDMR::processDataFirstHalfMS()\n{','void DSDDMR::processDataFirstHalfMS()\n{\n    m_dsdDecoder->m_dsdSymbol.trainDmrDataLevels();');p.write_text(s)

if __name__=="__main__":
    import sys
    apply(sys.argv[1])
