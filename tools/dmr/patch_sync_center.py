#!/usr/bin/env python3
"""Reproduce the BS-trained sync-center correction after existing vendor patches."""
def apply(root):
    path = root / 'native/vendor/dsdcc-dmr/dsd_symbol.cpp'
    text = path.read_text()
    old = '''    m_syncSymbolBuffer.push(m_symbol > 0 ? 1 : 3);
    m_nonInvertedSyncSymbolBuffer.push((m_invertedFSK ? (m_symbol <= 0) : (m_symbol > 0)) ? 1 : 3);'''
    new = '''    // Once BS sync has trained the sampler, both payload and sync decisions
    // must use its carrier center. Absolute zero can turn offset inner symbols
    // into false sync matches and discard otherwise valid embedded LC/voice.
    // Leave initial acquisition and MS/direct timing/levels unchanged.
    const int syncCenter = (m_dsdDecoder->getStationType() == DSDDecoder::DSDBaseStation && m_dmrSampler.trained()) ? m_center : 0;
    m_syncSymbolBuffer.push(m_symbol > syncCenter ? 1 : 3);
    m_nonInvertedSyncSymbolBuffer.push((m_invertedFSK ? (m_symbol <= syncCenter) : (m_symbol > syncCenter)) ? 1 : 3);'''
    if text.count(old) != 1:
        raise RuntimeError('Expected one unpatched sync-slicer block')
    path.write_text(text.replace(old, new))
