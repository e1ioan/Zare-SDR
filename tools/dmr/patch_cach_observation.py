"""Expose the received base-station CACH without changing legacy slot/voice timing."""
def apply(root):
    vendor = root / 'native/vendor/dsdcc-dmr'
    header = vendor / 'dmr.h'
    s = header.read_text()
    key = '    const DataBurst& dataBurst()'
    assert s.count(key) == 1
    s = s.replace(key, '''    struct CachFragment {
        unsigned generation=0, bits=0;
        int slot=-1, lcss=-1;
    };
    const CachFragment& cachFragment() const { return m_cachFragment; }
''' + key)
    header.write_text(s.replace('    DataBurst m_dataBurst;', '    DataBurst m_dataBurst;\n    CachFragment m_cachFragment;'))
    source = vendor / 'dmr.cpp'
    s = source.read_text()
    key = 'void DSDDMR::decodeCACH(unsigned char *cachBits)\n{'
    assert s.count(key) == 1
    source.write_text(s.replace(key, key + '''
    // TACT must be checked even when the voice scheduler predicts the next slot.
    unsigned char tact[7];
    memcpy(tact,cachBits,sizeof(tact));
    ++m_cachFragment.generation;
    m_cachFragment.lcss = -1;
    if (m_hamming_7_4.decode(tact)) {
        m_cachFragment.slot = tact[1];
        m_cachFragment.lcss = 2*tact[2]+tact[3];
        unsigned bits = 0;
        for (int i=7; i<24; ++i) bits = (bits<<1) | cachBits[i];
        m_cachFragment.bits = bits;
    }'''))
