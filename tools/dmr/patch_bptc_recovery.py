#!/usr/bin/env python3
"""Reproduce bounded whole-block BPTC correction before existing LC checks."""
from pathlib import Path
def apply(root):
    p=Path(root)/'native/vendor/dsdcc-dmr/dmr.cpp';s=p.read_text()
    assert s.count('#include "dmr.h"')==1
    s=s.replace('#include "dmr.h"','#include "dmr.h"\n#include "dmr_bptc.h"')
    old='            memcpy(m_rawLc,voiceEmbSigRawBits,128);'
    assert s.count(old)==1
    s=s.replace(old,old+'''
            // Preserve original bits for independent evidence. The radius-three
            // helper leaves uncorrectable input unchanged; existing row/FEC,
            // column parity, LC checksum and privacy/identity gates still apply.
            zare::correctDmrBptc(voiceEmbSigRawBits);''')
    p.write_text(s)
if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
