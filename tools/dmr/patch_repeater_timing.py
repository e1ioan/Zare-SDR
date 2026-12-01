#!/usr/bin/env python3
"""Reproduce repeater timing: transition acquisition, stable burst decisions."""
from pathlib import Path

def apply(root):
    p=Path(root)/'native/vendor/dsdcc-dmr/dsd_symbol.cpp'
    s=p.read_text()
    old='''bool DSDSymbol::pushSample(short sample)
{
    // matched filter'''
    assert s.count(old)==1
    s=s.replace(old,'''bool DSDSymbol::pushSample(short sample)
{
    // A repeater has continuous TDMA input. The squared-signal PLL can move
    // the decision point during payload, turning valid EMB/LC into errors.
    // Use transition timing during sync search and hold decisions within a
    // synchronized burst. Keep MS/direct quiet-slot handling unchanged.
    const bool repeater = m_dsdDecoder->getStationType() == DSDDecoder::DSDBaseStation;
    const bool trackDecisions = !repeater ||
        m_dsdDecoder->m_fsmState == DSDDecoder::DSDLookForSync;
    const bool usePll = m_pllLock && !repeater;

    // matched filter''')
    assert s.count('if (m_pllLock)')==1 and s.count('if (!m_pllLock)')==1
    s=s.replace('if (m_pllLock)','if (usePll)').replace('if (!m_pllLock)','if (!usePll)')
    old='if ((m_sampleIndex == 0) && (!m_noSignal))'
    assert s.count(old)==1
    s=s.replace(old,'if ((m_sampleIndex == 0) && (!m_noSignal) && trackDecisions)')
    assert s.count('            snapMinMax();')==1
    s=s.replace('            snapMinMax();','            if (trackDecisions) snapMinMax();')
    p.write_text(s)

if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
