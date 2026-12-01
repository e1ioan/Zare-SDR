#!/usr/bin/env python3
"""Reproduce DMR RRC, bounded BS sync training and Motorola FLCO0 recognition."""
from pathlib import Path


def apply(root):
    r=Path(root)/'native/vendor/dsdcc-dmr'
    p=r/'dsd_symbol.h';s=p.read_text().replace('#include "dsd_filters.h"','#include "dsd_filters.h"\n#include "dmr_symbol_sync.h"');s=s.replace('    void snapLevels(int nbSymbols);','    void trainDmrSync(const unsigned char* pattern, int length);\n    void snapLevels(int nbSymbols);');s=s.replace('    int m_symbol;', '    zare::DmrSymbolSync m_dmrSampler;\n    zare::DmrMatchedRrc m_matchedRrc;\n    int m_symbol;');p.write_text(s)
    p=r/'dsd_symbol.cpp';s=p.read_text()
    s=s.replace('    m_max = 0;', '    m_dmrSampler.reset();\n    m_max = 0;',1)
    s=s.replace('m_dsdDecoder->m_fsmState == DSDDecoder::DSDLookForSync;', '(m_dsdDecoder->m_fsmState == DSDDecoder::DSDLookForSync && !m_dmrSampler.trained());')
    s=s.replace('    // matched filter\n', '    const short matched=m_dsdDecoder->m_opts.use_cosine_filter ? m_matchedRrc.push(sample) : sample;\n\n    // matched filter\n',1)
    s=s.replace('    m_filteredSample = sample;', '    m_dmrSampler.push(matched);\n    if(repeater && m_dmrSampler.trained())sample=matched;\n    m_filteredSample = sample;',1)
    s=s.replace('        m_symbol = m_sum / m_count;', '        m_symbol = repeater && m_dmrSampler.trained() ? m_dmrSampler.symbol() : m_sum / m_count;')
    at=s.index('void DSDSymbol::snapLevels')
    code='''// A recognized BS sync trains timing, DC and outer-symbol levels. The
// existing protocol/LC checks still decide whether speech may be released.
void DSDSymbol::trainDmrSync(const unsigned char* pattern, int length)
{
    if(m_samplesPerSymbol!=10)return;
    zare::DmrSymbolSync::Fit fit{};
    if(!m_dmrSampler.fit(pattern,length,fit))return;
    m_sampleIndex-=fit.shift;
    m_center=fit.center; m_max=fit.outerHigh; m_min=fit.outerLow;
    m_umid=fit.upper; m_lmid=fit.lower;
    // Re-sample only the bounded burst lookback ending at this known sync.
    // DoubleBuffer::setBack updates both mirrored copies across wraparound.
    for(unsigned back=1;back<=90;++back) {
        const int sample=int(std::lround(m_dmrSampler.sample(9-fit.phase+(back-1)*10)));
        m_rawSymbolBuffer.setBack(back,sample);
        m_binSymbolBuffer.setBack(back,digitize(sample));
    }
    m_symbol=m_rawSymbolBuffer.getLatest();
}

'''
    s=s[:at]+code+s[at:];p.write_text(s)
    for name in ['dsd_decoder.cpp','dmr.cpp']:
        p=r/name;s=p.read_text()
        for kind in ['Data','Voice']:
            needle=f'if (syncEngine.isMatching(DSDSync::SyncDMR{kind}BS))\n'
            assert s.count(needle)==1
            at=s.index('{',s.index(needle))+1
            sym='m_dsdSymbol' if name=='dsd_decoder.cpp' else 'm_dsdDecoder->m_dsdSymbol'
            s=s[:at]+f'''\n            {{
                int length=0;
                const auto* pattern=DSDSync::getPattern(DSDSync::SyncDMR{kind}BS,length);
                {sym}.setFSK(4);
                {sym}.trainDmrSync(pattern,length);
            }}'''+s[at:]
        if name=='dmr.cpp':
            old='const bool voice=standard && (flco==0 || flco==3);';assert s.count(old)==1
            s=s.replace(old,'''// Motorola FID 0x10 FLCO0 carries the same group/source fields.
                // Other Motorola opcodes and unknown vendors remain unsupported.
                const bool motorolaGroup=bytes[1]==0x10 && !(bytes[0]&0x80) && flco==0;
                const bool voice=(standard && (flco==0 || flco==3)) || motorolaGroup;''')
            s=s.replace('Only validated ETSI standard group/private voice LC is supported.', 'Only validated ETSI voice LC and Motorola FID 0x10 FLCO0 are supported.')
            s=s.replace('Manufacturer-specific and protected LC content remain unsupported.', 'Other manufacturer-specific and protected LC content remain unsupported.')
        p.write_text(s)

if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
