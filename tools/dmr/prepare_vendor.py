#!/usr/bin/env python3
"""Reproduce the DMR-only extraction. Input: exact upstream checkout directories."""
from pathlib import Path
import re, shutil, sys
root=Path(__file__).resolve().parents[2]
dsd,mbe=map(Path,sys.argv[1:])
out=root/'native/vendor/dsdcc-dmr';out.mkdir(parents=True,exist_ok=True)
(root/'native/vendor/mbelib').mkdir(parents=True,exist_ok=True)
files='dmr dsd_decoder dsd_filters dsd_logger dsd_mbe dsd_opts dsd_state dsd_symbol dsd_sync dsd_upsample fec phaselock'.split()
for stem in files:
    for suffix in ['.cpp','.h']:
        shutil.copyfile(dsd/(stem+suffix),out/(stem+suffix))
for name in ['doublebuffer.h','runningmaxmin.h','iirfilter.h','export.h']:
    shutil.copyfile(dsd/name,out/name)
def edit(name,fn):
    p=out/name;p.write_text(fn(p.read_text()))
def function_remove(s,start):
    pos=s.index(start);brace=s.index('{',pos);depth=1;i=brace+1
    while depth:
        depth+=(s[i]=='{')-(s[i]=='}');i+=1
    return s[:pos]+s[i:]
def header(s):
    s=re.sub(r'#include "(?:ysf|dpmr|dstar|nxdn|locator).h"\n','',s)
    s=re.sub(r'^.*(?:const DSDDstar&|const DSDdPMR&|const DSDYSF&|const DSDNXDN&|DSDDstar m_|DSDYSF m_|DSDdPMR m_|DSDNXDN m_|LocPoint m_|void setMyPoint|void setDMRBasicPrivacyKey).*\n','',s,flags=re.M)
    return s
edit('dsd_decoder.h',header)
for name in ['dsd_state.h','dsd_state.cpp']:
    edit(name,lambda s: re.sub(r'^.*(?:p25p1_heuristics|P25Heuristics|initialize_p25_heuristics).*\n','',s,flags=re.M))
def decoder(s):
    s=s.replace('#include "timeutil.h"','')
    s=re.sub(r'^.*m_dsd(?:Dstar|YSF|DPMR|NXDN)\(this\),\n','',s,flags=re.M)
    s=function_remove(s,'void DSDDecoder::setDMRBasicPrivacyKey')
    start=s.index('        case DSDprocessDSTAR:');end=s.index('        default:',start)
    s=s[:start]+s[end:]
    start=s.index('    else if ((m_syncType == DSDSyncDStarP)');end=s.index('\n    else\n',start)
    s=s[:start]+s[end:]
    s=function_remove(s,'void DSDDecoder::formatStatusText')
    # upstream left slot-2 raw-ready flag uninitialized
    s=s.replace('m_mbeDVReady1(false),','m_mbeDVReady1(false),\n        m_mbeDVReady2(false),')
    return s
edit('dsd_decoder.cpp',decoder)
edit('dsd_opts.cpp',lambda s:s.replace('    dmr_bp_key = 0;\n',''))
edit('dsd_opts.h',lambda s:re.sub(r'^.*dmr_bp_key.*\n','',s,flags=re.M))
def dmrheader(s):
    s=s.replace('#define DMR_BP_KEYS_COUNT 255   //!< Basic Privacy Keys count','')
    s=s.replace('    void BasicPrivacyXOR(unsigned char *dibit, int pos);','')
    s=s.replace('    static const unsigned short BasicPrivacyKeys[DMR_BP_KEYS_COUNT];','')
    s=s.replace('    unsigned char getColorCode() const;', '''    unsigned char getColorCode() const;
    // Validated embedded LC only. No parsing of presentation text.
    struct SlotInfo {
        unsigned int source = 0, target = 0;
        unsigned int generation = 0;
        int colorCode = -1;
        int privacy = -1; // -1 unknown, 0 clear, 1 protected
        bool valid = false, group = false;
        unsigned char lc[9] = {};
    };
    const SlotInfo& slotInfo(int slot) const { return m_info[slot]; }
    unsigned long checksumFailures() const { return m_checksumFailures; }
    unsigned long signalingFailures() const { return m_signalingFailures; }
''')
    s=s.replace('    DSDDecoder *m_dsdDecoder;', '''    SlotInfo m_info[2];
    unsigned long m_checksumFailures = 0, m_signalingFailures = 0;
    DSDDecoder *m_dsdDecoder;''')
    return s
edit('dmr.h',dmrheader)
def dmr(s):
    s=re.sub(r'const unsigned short DSDDMR::BasicPrivacyKeys.*?\n};','',s,flags=re.S)
    s=function_remove(s,'void DSDDMR::BasicPrivacyXOR')
    s=re.sub(r'^.*BasicPrivacyXOR\(&dibit, mbeIndex\);\n','',s,flags=re.M)
    # Keep EMB privacy and color code separately per slot.
    marker='        m_lcss = (embBits[5] << 1) + embBits[6];'
    s=s.replace(marker,marker+'''
        if (m_slot < DSDDMRSlotUndefined) {
            auto& info = m_info[m_slot];
            info.colorCode = m_colorCode;
            info.privacy = embBits[4];
            if (info.privacy != 0) info.valid = false;
        }''')
    start=s.index('                unsigned char flco =',s.index('bool DSDDMR::processVoiceEmbeddedSignalling'))
    end=s.index('                return true; // we have a result',start)
    s=s[:start]+'''                // ETSI B.2.1/B.3.11: 72 LC bits, then checksum bits
                // in column 10 of rows 2..6. Verify corrected row parity too.
                unsigned char bits[72];
                int n = 0;
                for (int row=0; row<7; ++row)
                    for (int col=0; col<(row<2 ? 11 : 10); ++col)
                        bits[n++] = voiceEmbSigRawBits[row*16+col];
                unsigned int sum=0, expected=0;
                unsigned char bytes[9] = {};
                for (int b=0; b<9; ++b) {
                    for (int k=0; k<8; ++k) bytes[b]=(bytes[b]<<1)|bits[b*8+k];
                    sum += bytes[b];
                }
                for (int row=2; row<7; ++row)
                    expected=(expected<<1)|voiceEmbSigRawBits[row*16+10];
                bool parity=true;
                for (int col=0; col<16; ++col) {
                    unsigned char p=0;
                    for (int row=0; row<8; ++row) p ^= voiceEmbSigRawBits[row*16+col];
                    if (p) parity=false;
                }
                if (!parity || sum%31 != expected) {
                    ++m_checksumFailures;
                    if (m_slot < DSDDMRSlotUndefined) m_info[m_slot].valid=false;
                    return false;
                }
                const unsigned int flco=bytes[0]&0x3f;
                if (m_slot >= DSDDMRSlotUndefined) return false;
                auto& info=m_info[m_slot];
                // Only ETSI standard group/private voice LC. Unknown vendor,
                // protected LC, or encrypted service options never permit audio.
                info.valid = bytes[1]==0 && !(bytes[0]&0x80) && (flco==0 || flco==3);
                info.privacy = (bytes[2]&0x40) ? 1 : info.privacy;
                info.valid = info.valid && info.privacy==0;
                info.group=flco==0;
                info.source=(bytes[6]<<16)|(bytes[7]<<8)|bytes[8];
                info.target=(bytes[3]<<16)|(bytes[4]<<8)|bytes[5];
                memcpy(info.lc,bytes,9);
                ++info.generation;
                addresses.m_group=info.group;
                addresses.m_source=info.source;
                addresses.m_target=info.target;
''' +s[end:]
    # New data burst: invalidate old identity before parsing any payload.
    marker='void DSDDMR::processSlotTypePDU()\n{'
    s=s.replace(marker,marker+'''
    if (m_slot < DSDDMRSlotUndefined) {
        m_info[m_slot].valid=false;
        m_info[m_slot].privacy=-1;
    }
''')
    return s
edit('dmr.cpp',dmr)
# A separate vocoder adapter owns prediction state. DSDcc is raw-frame-only.
for name in ['COPYRIGHT','README.md','mbelib.h','mbelib.c','mbelib_const.h','ecc.c','ecc_const.h','ambe3600x2450.c','ambe3600x2450_const.h','imbe7200x4400.c','imbe7200x4400_const.h']:
    shutil.copyfile(mbe/name,root/'native/vendor/mbelib'/name)
print('DMR-only extraction prepared')
# Slot-isolated unvoiced synthesis noise; no libc-global random state.
p=root/'native/vendor/mbelib/mbelib.c'
s=p.read_text().replace('static float\nmbe_rand()', '''static _Thread_local unsigned int *zare_random_state;
void mbe_setRandomState(unsigned int *state) { zare_random_state = state; }
static float
mbe_rand()''').replace('  return ((float) rand () / (float) RAND_MAX);', '''  if (!zare_random_state) return 0.5f;
  unsigned int x = *zare_random_state;
  x ^= x << 13; x ^= x >> 17; x ^= x << 5;
  *zare_random_state = x;
  return (float)(x >> 8) / 16777216.0f;''')
p.write_text(s)
edit('dmr.h',lambda s:s.replace('    const SlotInfo& slotInfo', '    static void unpackVoice(const unsigned char *bytes, char frame[4][24]);\n    const SlotInfo& slotInfo'))
p=out/'dmr.cpp';s=p.read_text();pos=s.index('DSDDMR::DSDDMR(')
s=s[:pos]+'''void DSDDMR::unpackVoice(const unsigned char *bytes, char frame[4][24]) {
    memset(frame,0,4*24);
    for (int i=0; i<36; ++i) {
        unsigned char dibit=(bytes[i/4]>>(6-2*(i%4)))&3;
        frame[rW[i]][rX[i]]=(dibit>>1)&1;
        frame[rY[i]][rZ[i]]=dibit&1;
    }
}

'''+s[pos:]
# Do not assemble disordered EMB fragments or retain a partially corrected LC.
a=s.index('        unsigned char parityCheck = 0;',s.index('bool DSDDMR::processVoiceEmbeddedSignalling'))
b=s.index('        if (voiceEmbSig_dibitsIndex == 16*4)',a)
s=s[:a]+'''        if (m_lcss == FirstLC) {
            voiceEmbSig_dibitsIndex=0;
            memset(voiceEmbSigRawBits,0,128);
            voiceEmbSig_OK=true;
        } else if (!voiceEmbSig_OK ||
                   (m_lcss==ContLC_CSBK && voiceEmbSig_dibitsIndex!=16 && voiceEmbSig_dibitsIndex!=32) ||
                   (m_lcss==LastLC_CSBK && voiceEmbSig_dibitsIndex!=48)) {
            voiceEmbSig_OK=false;
            ++m_signalingFailures;
            return false;
        }
        for (int i=0; i<16; ++i) {
            int n=voiceEmbSig_dibitsIndex++;
            voiceEmbSigRawBits[m_embSigInterleave[2*n]]=(m_voiceEmbSig_dibits[i]>>1)&1;
            voiceEmbSigRawBits[m_embSigInterleave[2*n+1]]=m_voiceEmbSig_dibits[i]&1;
        }
''' +s[b:]
s=s.replace(' // TODO: 5 bit checksum','')
s=s.replace('info.valid = info.valid && info.privacy==0;', '')
s=s.replace('info.valid = false;\n        }','info.valid = false;\n        }')
# Preserve raw matrix for an independently implemented metadata oracle.
s=s.replace('if (m_hamming_16_11_4.decode(voiceEmbSigRawBits, 0, 7))', '''memcpy(m_rawLc,voiceEmbSigRawBits,128);
            if (m_hamming_16_11_4.decode(voiceEmbSigRawBits, 0, 7))''')
s=s.replace('                voiceEmbSig_OK = false;\n            }','''                voiceEmbSig_OK = false;
                ++m_signalingFailures;
                if (m_slot < DSDDMRSlotUndefined) m_info[m_slot].valid=false;
            }''')
p.write_text(s)
edit('dmr.h',lambda s:s.replace('    unsigned long checksumFailures()', '    const unsigned char* rawLc() const { return m_rawLc; }\n    unsigned long checksumFailures()').replace('    SlotInfo m_info[2];','    unsigned char m_rawLc[128] = {};\n    SlotInfo m_info[2];'))
# A superframe is a privacy/identity validation interval, never inherit the
# previous caller into newly acquired voice sync. Buffering belongs to host.
edit('dmr.h',lambda s:s.replace('unsigned int generation = 0;', 'unsigned int generation = 0, superframe = 0;'))
p=out/'dmr.cpp';s=p.read_text()
start=s.index('void DSDDMR::processVoiceFirstHalf(unsigned int shiftBack)')
pos=s.index('        processVoiceDibit(dibit_p[m_symbolIndex]);',start)
s=s[:pos]+'''        if (m_symbolIndex==12 && m_slot < DSDDMRSlotUndefined) {
            auto& info=m_info[m_slot];
            ++info.superframe;
            info.valid=false;
            info.privacy=-1;
        }
'''+s[pos:]
p.write_text(s)
# Upstream multi-codeword correction erroneously flips the first row even
# when a later row has a syndrome. Keep correction inside the current row.
def fix_hamming(s):
    start=s.index('bool Hamming_16_11_4::decode(')
    end=s.index('// ========================================================================================',start)
    part=s[start:end].replace('rxBits[m_corr[syndromeI]] ^= 1;', 'rxBits[16*ic + m_corr[syndromeI]] ^= 1;')
    return s[:start]+part+s[end:]
edit('fec.cpp',fix_hamming)
# JMBE 2.1.1 AMBEFrame documents the corrected PRBA low-bit allocation.
# Keep this explicit patch: old mbelib follows the older ICD allocation.
p=root/'native/vendor/mbelib/ambe3600x2450.c';s=p.read_text()
s=s.replace('  b3 |= ambe_d[40];','  b3 |= ambe_d[43];')
s=s.replace('  b4 |= ambe_d[41]<<2;\n  b4 |= ambe_d[42]<<1;\n  b4 |= ambe_d[43];','  b4 |= ambe_d[40]<<2;\n  b4 |= ambe_d[41]<<1;\n  b4 |= ambe_d[42];')
p.write_text(s)
# A failed EMB QR check must not inherit the last clear indication.
p=out/'dmr.cpp';s=p.read_text();start=s.index('bool DSDDMR::processEMB()');end=s.index('bool DSDDMR::processVoiceEmbeddedSignalling',start)
part=s[start:end].replace('    else\n    {\n        return false;', '''    else
    {
        ++m_signalingFailures;
        if (m_slot < DSDDMRSlotUndefined) {
            m_info[m_slot].valid=false;
            m_info[m_slot].privacy=-1;
        }
        return false;''')
p.write_text(s[:start]+part+s[end:])
# At L=56, the interpolation endpoint has delta=0 but upstream still reads
# harmonic 57 (one past the 0..56 array). Clamp the unused neighbor safely.
p=root/'native/vendor/mbelib/ambe3600x2450.c'
s=p.read_text().replace('prev_mp->log2Ml[intkl[l] + 1]', 'prev_mp->log2Ml[intkl[l] < 56 ? intkl[l] + 1 : 56]')
p.write_text(s)
# A protected service option in validated LC remains authoritative until a new
# superframe. A later EMB PI=0 must never reopen synthesis for that LC.
edit('dmr.h',lambda s:s.replace('bool valid = false, group = false;', 'bool valid = false, group = false, protectedLc = false;'))
p=out/'dmr.cpp';s=p.read_text()
s=s.replace('info.privacy = embBits[4];', 'info.privacy = (embBits[4] || info.protectedLc) ? 1 : 0;')
s=s.replace('info.privacy = (bytes[2]&0x40) ? 1 : info.privacy;', 'info.protectedLc = (bytes[2]&0x40)!=0;\n                info.privacy = info.protectedLc ? 1 : info.privacy;')
s=s.replace('            info.privacy=-1;\n        }\n        processVoiceDibit', '            info.privacy=-1;\n            info.protectedLc=false;\n        }\n        processVoiceDibit')
p.write_text(s)
# LC integrity remains authoritative; the engine separately owns the optional
# diagnostic privacy mute. Reproduce the checked-in vendor change as well.
p=out/'dmr.cpp';s=p.read_text()
old='            if (info.privacy != 0) info.valid = false;'
assert s.count(old)==1
s=s.replace(old, '''            // LC validity is independent of privacy. The engine owns the mute gate.
            // Keep the protected-LC latch above even during the diagnostic override.''')
old='''                // Only ETSI standard group/private voice LC. Unknown vendor,
                // protected LC, or encrypted service options never permit audio.'''
assert s.count(old)==1
s=s.replace(old, '''                // Only validated ETSI standard group/private voice LC is supported.
                // Manufacturer-specific and protected LC content remain unsupported.
                // Service-options privacy is separate and muted by default.''')
p.write_text(s)
# Bounded, checksum-validated talker-alias/GPS continuation, never a new identity.
import runpy
runpy.run_path(str(Path(__file__).with_name('patch_aux_context.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_handheld.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_mobile_integrity.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_repeater_timing.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_bptc_recovery.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_matched_sync.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_keyed_data.py')))['apply'](root)

runpy.run_path(str(Path(__file__).with_name('patch_mobile_data.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_sync_center.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_cach_observation.py')))['apply'](root)
runpy.run_path(str(Path(__file__).with_name('patch_basic_voice.py')))['apply'](root)

# YSF full-rate synthesis has the same harmonic-56 interpolation endpoint.
p=root/'native/vendor/mbelib/imbe7200x4400.c'
s = p.read_text()
endpoint = 'prev_mp->log2Ml[intkl[l] + 1]'
assert s.count(endpoint) == 2
p.write_text(s.replace(endpoint, 'prev_mp->log2Ml[intkl[l] < 56 ? intkl[l] + 1 : 56]'))
