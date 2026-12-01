#!/usr/bin/env python3
"""Pinned extraction extension: final parity-row correction and CC boundary."""
from pathlib import Path

def apply(root):
    p=Path(root)/'native/vendor/dsdcc-dmr/dmr.cpp'
    s=p.read_text()
    old='if(info.contextValid && info.contextColor!=m_colorCode)info.contextValid=false;'
    assert s.count(old)==1
    s=s.replace(old,'''if(info.contextValid && info.contextColor!=m_colorCode) {
                // New color cannot inherit IDs/permission from the previous LC.
                info.valid=false;info.contextValid=false;
            }''')
    old='''                bool parity=true;
                for (int col=0; col<16; ++col) {'''
    assert s.count(old)==1
    s=s.replace(old,'''                bool parity=true;int parityErrors=0, parityColumn=-1;
                for (int col=0; col<16; ++col) {''')
    old='if (p) parity=false;'
    assert s.count(old)==1
    s=s.replace(old,'if (p) {parity=false;++parityErrors;parityColumn=col;}')
    old='''                if (!parity || sum%31 != expected) {'''
    assert s.count(old)==1
    s=s.replace(old,'''                // All seven data/checksum rows passed SECDED above.
                // one remaining column syndrome identifies a correctable bit
                // in the unprotected final parity row. Correct at most one;
                // checksum failure, multiple syndromes or failed rows reject.
                // Same BPTC code and correction bound on BS/MS/direct bursts.
                if(parityErrors==1 && sum%31==expected) {
                    voiceEmbSigRawBits[112+parityColumn]^=1;
                    parity=true;
                }
                if (!parity || sum%31 != expected) {''')
    p.write_text(s)

if __name__=='__main__':
    import sys
    apply(Path(sys.argv[1]))
