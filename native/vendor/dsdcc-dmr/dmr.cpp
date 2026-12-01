///////////////////////////////////////////////////////////////////////////////////
// Copyright (C) 2016 Edouard Griffiths, F4EXB.                                  //
//                                                                               //
// This program is free software; you can redistribute it and/or modify          //
// it under the terms of the GNU General Public License as published by          //
// the Free Software Foundation as version 3 of the License, or                  //
//                                                                               //
// This program is distributed in the hope that it will be useful,               //
// but WITHOUT ANY WARRANTY; without even the implied warranty of                //
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the                  //
// GNU General Public License V3 for more details.                               //
//                                                                               //
// You should have received a copy of the GNU General Public License             //
// along with this program. If not, see <http://www.gnu.org/licenses/>.          //
///////////////////////////////////////////////////////////////////////////////////

#include <iostream>
#include <string.h>
#include "dmr.h"
#include "dmr_bptc.h"
#include "dsd_decoder.h"
#include "dsd_sync.h"

namespace DSDcc
{

const int DSDDMR::m_cachInterleave[24]   = {0, 7, 8, 9, 1, 10, 11, 12, 2, 13, 14, 15, 3, 16, 4, 17, 18, 19, 5, 20, 21, 22, 6, 23};
const int DSDDMR::m_embSigInterleave[128] = {
        0,  16,  32,  48,  64,  80,  96, 112,
        1,  17,  33,  49,  65,  81,  97, 113,
        2,  18,  34,  50,  66,  82,  98, 114,
        3,  19,  35,  51,  67,  83,  99, 115,
        4,  20,  36,  52,  68,  84, 100, 116,
        5,  21,  37,  53,  69,  85, 101, 117,
        6,  22,  38,  54,  70,  86, 102, 118,
        7,  23,  39,  55,  71,  87, 103, 119,
        8,  24,  40,  56,  72,  88, 104, 120,
        9,  25,  41,  57,  73,  89, 105, 121,
       10,  26,  42,  58,  74,  90, 106, 122,
       11,  27,  43,  59,  75,  91, 107, 123,
       12,  28,  44,  60,  76,  92, 108, 124,
       13,  29,  45,  61,  77,  93, 109, 125,
       14,  30,  46,  62,  78,  94, 110, 126,
       15,  31,  47,  63,  79,  95, 111, 127,
};
//ETSI TS 102 361-1 9.3.6. Data Type
const char *DSDDMR::m_slotTypeText[DMR_TYPES_COUNT] = {
        "PIH",
        "VLC",
        "TLC",
        "CSB",
        "MBH",
        "MBC",
        "DAH",
        "D12",
        "D34",
        "IDL",
        "D01",
        "USB"
};

/*
 * DMR AMBE interleave schedule
 */
// bit 1
const int DSDDMR::rW[36] = {
  0, 1, 0, 1, 0, 1,
  0, 1, 0, 1, 0, 1,
  0, 1, 0, 1, 0, 1,
  0, 1, 0, 1, 0, 2,
  0, 2, 0, 2, 0, 2,
  0, 2, 0, 2, 0, 2
};

const int DSDDMR::rX[36] = {
  23, 10, 22, 9, 21, 8,
  20, 7, 19, 6, 18, 5,
  17, 4, 16, 3, 15, 2,
  14, 1, 13, 0, 12, 10,
  11, 9, 10, 8, 9, 7,
  8, 6, 7, 5, 6, 4
};

// bit 0
const int DSDDMR::rY[36] = {
  0, 2, 0, 2, 0, 2,
  0, 2, 0, 3, 0, 3,
  1, 3, 1, 3, 1, 3,
  1, 3, 1, 3, 1, 3,
  1, 3, 1, 3, 1, 3,
  1, 3, 1, 3, 1, 3
};

const int DSDDMR::rZ[36] = {
  5, 3, 4, 2, 3, 1,
  2, 0, 1, 13, 0, 12,
  22, 11, 21, 10, 20, 9,
  19, 8, 18, 7, 17, 6,
  16, 5, 15, 4, 14, 3,
  13, 2, 12, 1, 11, 0
};

// MotoTRBO algo only. Hytera don`t use hardcoded keys

// ========================================================================================

void DSDDMR::unpackVoice(const unsigned char *bytes, char frame[4][24]) {
    memset(frame,0,4*24);
    for (int i=0; i<36; ++i) {
        unsigned char dibit=(bytes[i/4]>>(6-2*(i%4)))&3;
        frame[rW[i]][rX[i]]=(dibit>>1)&1;
        frame[rY[i]][rZ[i]]=dibit&1;
    }
}

DSDDMR::DSDDMR(DSDDecoder *dsdDecoder) :
        m_dsdDecoder(dsdDecoder),
        m_symbolIndex(0),
        m_cachSymbolIndex(0),
        m_burstType(DSDDMRBurstNone),
        m_slot(DSDDMRSlotUndefined),
        m_continuation(false),
        m_cachOK(false),
        m_lcss(SingleLC_FirstCSBK),
        m_colorCode(0),
        m_dataType(DSDDMRDataUnknown),
        m_voice1EmbSig_dibitsIndex(0),
        m_voice1EmbSig_OK(false),
        m_voice2EmbSig_dibitsIndex(0),
        m_voice2EmbSig_OK(false),
        m_voice1FrameCount(DMR_VOX_SUPERFRAME_LEN),
        m_voice2FrameCount(DMR_VOX_SUPERFRAME_LEN)
{
    m_slotText = m_dsdDecoder->m_state.slot0light;
    w = 0;
    x = 0;
    y = 0;
    z = 0;

    memset(m_slotTypePDU_dibits, 0, 10);
    memset(m_cachBits, 0, 24);
    memset(m_emb_dibits, 0, 8);
    memset(m_voiceEmbSig_dibits, 0, 16);
    memset(m_voice1EmbSigRawBits, 0, 16*8);
    memset(m_voice2EmbSigRawBits, 0, 16*8);
    memset(m_syncDibits, 0, 24);
    memset(m_mbeDVFrame, 0, 9);
}

DSDDMR::~DSDDMR()
{
}

void DSDDMR::initData()
{
//    std::cerr << "DSDDMR::initData" << std::endl;
    m_burstType = DSDDMRBaseStation;
    for(auto& info:m_info) {info.inputKind=0;info.slotKnown=true;}
    processDataFirstHalf(90+1);
}

void DSDDMR::selectMobileSlot() {
    m_dsdDecoder->m_dsdSymbol.setNoSignal(false);
    const int direct=m_dsdDecoder->getDMRDirectSlot();
    m_slot=direct==2?DSDDMRSlot2:DSDDMRSlot1;
    m_slotText=m_slot==DSDDMRSlot1?m_dsdDecoder->m_state.slot0light:m_dsdDecoder->m_state.slot1light;
    for(auto& info:m_info) {info.inputKind=direct?2:1;info.slotKnown=direct!=0;}
}

void DSDDMR::initDataMS()
{
//    std::cerr << "DSDDMR::initDataMS" << std::endl;
    m_burstType = DSDDMRMobileStation;
    selectMobileSlot();
    processDataFirstHalfMS();
}

void DSDDMR::initVoice()
{
//    std::cerr << "DSDDMR::initVoice" << std::endl;
    m_burstType = DSDDMRBaseStation;
    for(auto& info:m_info) {info.inputKind=0;info.slotKnown=true;}
    processVoiceFirstHalf(90+1);
}

void DSDDMR::initVoiceMS()
{
//    std::cerr << "DSDDMR::initVoiceMS" << std::endl;
    m_burstType = DSDDMRMobileStation;
    selectMobileSlot();
    processVoiceFirstHalfMS();
}

void DSDDMR::processData()
{
    if ((!m_cachOK) && (m_burstType == DSDDMRBaseStation))
    {
        m_slotText = m_dsdDecoder->m_state.slot0light;
        memcpy(m_dsdDecoder->m_state.slot0light, "/-- UNK", 7);
        m_dsdDecoder->resetFrameSync();
        return; // abort
    }

    int dibit = m_dsdDecoder->m_dsdSymbol.getDibit(); // get dibit from symbol

    processDataDibit(dibit);

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
        if (m_slot == DSDDMRSlot1)
        {
            if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN) // continuation expected on slot + 2
            {
                std::cerr << "DSDDMR::processData: error: remaining voice in slot1" << std::endl;

                if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 2
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRsyncOrSkip; // sync lookup or skip in slot 2
                    m_continuation = false; // TODO: true or false?
                }
            }
            else
            {
                if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 2
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->resetFrameSync(); // back to sync
                    m_continuation = false;
                }
            }
        }
        else if (m_slot == DSDDMRSlot2)
        {
            if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN) // continuation expected on slot + 2
            {
                std::cerr << "DSDDMR::processData: error: remaining voice in slot2" << std::endl;

                if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 1
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRsyncOrSkip; // sync lookup or skip in slot 1
                    m_continuation = false; // TODO: true or false?
                }
            }
            else
            {
                if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 1
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->resetFrameSync(); // back to sync
                    m_continuation = false;
                }
            }
        }

        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }

    m_cachSymbolIndex++; // last dibit counts
}

void DSDDMR::processDataMS()
{
    int dibit = m_dsdDecoder->m_dsdSymbol.getDibit(); // get dibit from symbol

    processDataDibit(dibit);

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
        m_dsdDecoder->resetFrameSync(); // back to sync
        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }
}

void DSDDMR::processVoice()
{
    if ((!m_cachOK) && (m_burstType == DSDDMRBaseStation))
    {
        m_slotText = m_dsdDecoder->m_state.slot0light;
        memcpy(m_dsdDecoder->m_state.slot0light, "/-- UNK", 7);
        m_voice1FrameCount = DMR_VOX_SUPERFRAME_LEN;
        m_voice2FrameCount = DMR_VOX_SUPERFRAME_LEN;
        m_dsdDecoder->resetFrameSync();
        return; // abort
    }

    int dibit = m_dsdDecoder->m_dsdSymbol.getDibit(); // get dibit from symbol

    processVoiceDibit(dibit);

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
        if (m_slot == DSDDMRSlot1)
        {
            m_voice1FrameCount++;

            if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN) // continuation expected on slot + 2
            {
                if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 2
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRsyncOrSkip; // sync lookup or skip in slot 2
                    m_continuation = false; // TODO: true or false ?
                }
            }
            else // no super frame on going on this slot
            {
                m_dsdDecoder->m_voice1On = false;

                if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 2
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->resetFrameSync(); // back to sync
                    m_continuation = false;
                }
            }
        }
        else if (m_slot == DSDDMRSlot2)
        {
            m_voice2FrameCount++;

            if (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN) // continuation expected on slot + 2
            {
                if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 1
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRsyncOrSkip; // sync lookup or skip in slot 1
                    m_continuation = false; // TODO: true or false ?
                }
            }
            else
            {
                m_dsdDecoder->m_voice2On = false;

                if (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN)
                {
                    m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice; // voice continuation in slot 1
                    m_continuation = true;
                }
                else
                {
                    m_dsdDecoder->resetFrameSync(); // back to sync
                    m_continuation = false;
                }
            }
        }

        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }

    m_cachSymbolIndex++; // last dibit counts
}

void DSDDMR::processSyncOrSkip()
{
    const int sync_db_size = IN_DIBITS(DMR_SYNC_LEN);
    const DSDSync::SyncPattern patterns[2] = { DSDSync::SyncDMRDataBS, DSDSync::SyncDMRVoiceBS };

    if (m_symbolIndex > sync_db_size) // accumulate enough symbols to look for a sync
    {
        DSDSync syncEngine;
        syncEngine.matchSome(m_dsdDecoder->m_dsdSymbol.getSyncDibitBack(sync_db_size), sync_db_size, patterns, 2);

        if (syncEngine.isMatching(DSDSync::SyncDMRDataBS))
        {
            {
                int length=0;
                const auto* pattern=DSDSync::getPattern(DSDSync::SyncDMRDataBS,length);
                m_dsdDecoder->m_dsdSymbol.setFSK(4);
                m_dsdDecoder->m_dsdSymbol.trainDmrSync(pattern,length);
            }
//		    std::cerr << "DSDDMR::processSyncOrSkip: data sync" << std::endl;
            processDataFirstHalf(90);
            m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRdata;
            return;
        }
        else if (syncEngine.isMatching(DSDSync::SyncDMRVoiceBS))
        {
            {
                int length=0;
                const auto* pattern=DSDSync::getPattern(DSDSync::SyncDMRVoiceBS,length);
                m_dsdDecoder->m_dsdSymbol.setFSK(4);
                m_dsdDecoder->m_dsdSymbol.trainDmrSync(pattern,length);
            }
//		    std::cerr << "DSDDMR::processSyncOrSkip: voice sync" << std::endl;
            processVoiceFirstHalf(90);
            m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice;
            return;
        }
    }

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
        // return to voice super frame
        m_slot = (DSDDMRSlot) (((int) m_slot + 1) % 2); // to keep the slot in the next slot period fake a slot reversal
        m_continuation = true;
        m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoice;
        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }

    m_cachSymbolIndex++; // last dibit counts
}

void DSDDMR::processVoiceMS()
{
    int dibit = m_dsdDecoder->m_dsdSymbol.getDibit(); // get dibit from symbol

    processVoiceDibit(dibit);

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
        auto& count=m_slot==DSDDMRSlot1?m_voice1FrameCount:m_voice2FrameCount;
        ++count;
//        std::cerr << "DSDDMR::processVoiceMS: " << m_symbolIndex << " : " << m_voice1FrameCount << std::endl;

        if (count < DMR_VOX_SUPERFRAME_LEN) // continuation expected on slot + 2
        {
            m_dsdDecoder->m_dsdSymbol.setNoSignal(true);
            m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRSkipMS; // skip next slot
        }
        else // no super frame on going on this slot
        {
            if(m_slot==DSDDMRSlot1)m_dsdDecoder->m_voice1On=false;
            else m_dsdDecoder->m_voice2On=false;
            m_dsdDecoder->m_dsdSymbol.setNoSignal(true);
            m_dsdDecoder->m_fsmState=DSDDecoder::DSDprocessDMRSkipMS; // protect levels in final quiet slot
        }

        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }
}

void DSDDMR::processSkipMS()
{

    if (m_symbolIndex == IN_DIBITS(DMR_TS_LEN) - 1) // last dibit
    {
//        std::cerr << "DSDDMR::processSkipMS: " << m_symbolIndex << std::endl;
        // return to voice super frame
        m_dsdDecoder->m_dsdSymbol.setNoSignal(false);
        if((m_slot==DSDDMRSlot1?m_voice1FrameCount:m_voice2FrameCount)>=DMR_VOX_SUPERFRAME_LEN)
            m_dsdDecoder->resetFrameSync();
        else m_dsdDecoder->m_fsmState = DSDDecoder::DSDprocessDMRvoiceMS;
        m_symbolIndex = 0;
    }
    else
    {
        m_symbolIndex++;
    }
}

void DSDDMR::processDataFirstHalf(unsigned int shiftBack)
{
    unsigned char *dibit_p = m_dsdDecoder->m_dsdSymbol.getDibitBack(shiftBack);

//    std::cerr << "DSDDMR::processDataFirstHalf" << std::endl;

    for (m_symbolIndex = 0; m_symbolIndex < 90; m_symbolIndex++, m_cachSymbolIndex++)
    {
        processDataDibit(dibit_p[m_symbolIndex]);
    }
}

void DSDDMR::processDataFirstHalfMS()
{
    m_dsdDecoder->m_dsdSymbol.trainDmrDataLevels();
    m_dsdDecoder->m_dsdSymbol.resliceRecentDibits(79);
    unsigned char *dibit_p = m_dsdDecoder->m_dsdSymbol.getDibitBack(78+1);

//    std::cerr << "DSDDMR::processDataFirstHalfMS" << std::endl;

    for (m_symbolIndex = 12; m_symbolIndex < 90; m_symbolIndex++, m_cachSymbolIndex++)
    {
        processDataDibit(dibit_p[m_symbolIndex-12]);
    }
}

void DSDDMR::processVoiceFirstHalf(unsigned int shiftBack)
{
    unsigned char *dibit_p = m_dsdDecoder->m_dsdSymbol.getDibitBack(shiftBack);

//    std::cerr << "DSDDMR::processVoiceFirstHalf" << std::endl;

    for (m_symbolIndex = 0; m_symbolIndex < 90; m_symbolIndex++, m_cachSymbolIndex++)
    {
        if (m_symbolIndex==12 && m_slot < DSDDMRSlotUndefined) {
            auto& info=m_info[m_slot];
            info.inputKind=0;info.slotKnown=true;
            ++info.superframe;
            if(m_slot==DSDDMRSlot1)m_voice1FrameCount=0;else m_voice2FrameCount=0;
            info.valid=false;
            info.privacy=-1;
            info.embPrivacy=-1;info.lastPI=-1;info.auxiliary=false; // this superframe must validate its own EMB/LC
        }
        processVoiceDibit(dibit_p[m_symbolIndex]);
    }

    if (m_slot == DSDDMRSlot1)
    {
        m_voice1FrameCount = 0;
        m_dsdDecoder->m_voice1On = true;
        m_voice1EmbSig_dibitsIndex = 0;
        m_voice1EmbSig_OK = true;
    }
    else if (m_slot == DSDDMRSlot2)
    {
        m_voice2FrameCount = 0;
        m_dsdDecoder->m_voice2On = true;
        m_voice2EmbSig_dibitsIndex = 0;
        m_voice2EmbSig_OK = true;
    }
    else // invalid
    {
        m_voice1FrameCount = DMR_VOX_SUPERFRAME_LEN;
        m_voice2FrameCount = DMR_VOX_SUPERFRAME_LEN;
        m_dsdDecoder->m_voice1On = false;
        m_dsdDecoder->m_voice2On = false;
        m_voice1EmbSig_OK = false;
        m_voice2EmbSig_OK = false;
    }

}

void DSDDMR::processVoiceFirstHalfMS()
{
    m_dsdDecoder->m_dsdSymbol.resliceRecentDibits(79);
    unsigned char *dibit_p = m_dsdDecoder->m_dsdSymbol.getDibitBack(78+1); // no CACH with MS

    if(m_slot==DSDDMRSlot1)m_voice1FrameCount=0;else m_voice2FrameCount=0;
    auto& info=m_info[m_slot];++info.superframe;info.valid=false;info.privacy=-1;
    info.embPrivacy=-1;info.lastPI=-1;info.auxiliary=false;
    for (m_symbolIndex = 12; m_symbolIndex < 90; m_symbolIndex++, m_cachSymbolIndex++)
    {
        processVoiceDibit(dibit_p[m_symbolIndex-12]);
    }

    // A single MS stream has no CACH. Only a slot-specific sync proves TS1/TS2.
    memcpy(&m_slotText[4], "VOX", 3);
    if(m_slot==DSDDMRSlot1) {
        m_voice1FrameCount=0;m_dsdDecoder->m_voice1On=true;
        m_voice1EmbSig_dibitsIndex=0;m_voice1EmbSig_OK=true;
    } else {
        m_voice2FrameCount=0;m_dsdDecoder->m_voice2On=true;
        m_voice2EmbSig_dibitsIndex=0;m_voice2EmbSig_OK=true;
    }
}

void DSDDMR::processDataDibit(unsigned char dibit)
{
    int nextPartOff = IN_DIBITS(DMR_CACH_LEN);

    // CACH

    if (m_symbolIndex < nextPartOff)
    {
        if (m_burstType == DSDDMRBaseStation)
        {
            m_cachBits[m_cachInterleave[2*m_symbolIndex]]   = (dibit >> 1) & 1;
            m_cachBits[m_cachInterleave[2*m_symbolIndex+1]] = dibit & 1;

            if(m_symbolIndex == nextPartOff-1)
            {
                decodeCACH(m_cachBits);

    //            std::cerr << "DSDDMR::processDataDibit: start frame:"
    //                    << " slot: " << (int) m_slot
    //                    << " VC1: " << m_voice1FrameCount
    //                    << " VC2: " << m_voice2FrameCount << std::endl;
            }
        }
        return;
    }

    // data first half
    nextPartOff += IN_DIBITS(DMR_DATA_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        const int bit=2*(m_symbolIndex-12);
        m_dataBits[bit]=(dibit>>1)&1;m_dataBits[bit+1]=dibit&1;
        return;
    }

    // Slot Type first half
    nextPartOff += IN_DIBITS(DMR_SLOT_TYPE_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        m_slotTypePDU_dibits[m_symbolIndex - IN_DIBITS(DMR_CACH_LEN + DMR_DATA_PART_LEN)] = dibit;
        return;
    }

    // Sync or embedded signalling
    nextPartOff += IN_DIBITS(DMR_SYNC_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        // TODO
        return;
    }

    // Slot Type second half
    nextPartOff += IN_DIBITS(DMR_SLOT_TYPE_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        int slotTypePDUOff = IN_DIBITS(DMR_SLOT_TYPE_PART_LEN) +
            m_symbolIndex - IN_DIBITS(DMR_CACH_LEN + DMR_DATA_PART_LEN +
                                      DMR_SLOT_TYPE_PART_LEN + DMR_SYNC_LEN);
        m_slotTypePDU_dibits[slotTypePDUOff] = dibit;

        if (m_symbolIndex == nextPartOff - 1)
        {
            processSlotTypePDU();
        }
        return;
    }

    // data second half
    nextPartOff += IN_DIBITS(DMR_DATA_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        const int bit=98+2*(m_symbolIndex-95);
        m_dataBits[bit]=(dibit>>1)&1;m_dataBits[bit+1]=dibit&1;
        if(m_symbolIndex==143) {
            ++m_dataBurst.generation;
            m_dataBurst.slot=m_slot<DSDDMRSlotUndefined?int(m_slot):-1;
            m_dataBurst.type=m_validDataType;m_dataBurst.color=m_colorCode;
            m_dataBurst.inputKind=m_slot<DSDDMRSlotUndefined?m_info[m_slot].inputKind:-1;
            memcpy(m_dataBurst.bits,m_dataBits,196);
        }
        return;
    }
}



void DSDDMR::processVoiceDibit(unsigned char dibit)
{
    int nextPartOff = IN_DIBITS(DMR_CACH_LEN);
    int CurOff = 0;
    // CACH

    if (m_symbolIndex < nextPartOff)
    {
        if (m_burstType == DSDDMRBaseStation)
        {
            m_cachBits[m_cachInterleave[2*m_symbolIndex]]   = (dibit >> 1) & 1;
            m_cachBits[m_cachInterleave[2*m_symbolIndex+1]] = dibit & 1;

            if(m_symbolIndex == nextPartOff-1)
            {
                decodeCACH(m_cachBits);

                if (m_cachOK)
                {
                    if (m_slot == DSDDMRSlot1) {
                        memcpy(&m_dsdDecoder->m_state.slot0light[4], "VOX", 3);
                    } else if (m_slot == DSDDMRSlot2) {
                        memcpy(&m_dsdDecoder->m_state.slot1light[4], "VOX", 3);
                    }
                }

    //            std::cerr << "DSDDMR::processVoiceDibit: start frame:"
    //                    << " slot: " << (int) m_slot
    //                    << " VC1: " << m_voice1FrameCount
    //                    << " VC2: " << m_voice2FrameCount << std::endl;
            }
        }
        return;
    }

    // voice frame 1
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_VOCODER_FRAME_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        int mbeIndex = m_symbolIndex - IN_DIBITS(DMR_CACH_LEN);

        if (mbeIndex == 0)
        {
            w = rW;
            x = rX;
            y = rY;
            z = rZ;

            if (m_slot == DSDDMRSlot1) {
                memset((void *) m_dsdDecoder->m_mbeDVFrame1, 0, IN_BYTES(DMR_VOCODER_FRAME_LEN)); // initialize DVSI frame 1
            } else {
                memset((void *) m_dsdDecoder->m_mbeDVFrame2, 0, IN_BYTES(DMR_VOCODER_FRAME_LEN)); // initialize DVSI frame 2
            }
        }


        m_dsdDecoder->ambe_fr[*w][*x] = (1 & (dibit >> 1)); // bit 1
        m_dsdDecoder->ambe_fr[*y][*z] = (1 & dibit);        // bit 0
        w++;
        x++;
        y++;
        z++;

        if (m_slot == DSDDMRSlot1) {
            storeSymbolDV(m_dsdDecoder->m_mbeDVFrame1, mbeIndex, dibit); // store dibit for DVSI hardware decoder
        } else { // it does not matter if CACH is undefined as it will be aborted later
            storeSymbolDV(m_dsdDecoder->m_mbeDVFrame2, mbeIndex, dibit); // store dibit for DVSI hardware decoder
        }

        if (mbeIndex == IN_DIBITS(DMR_VOCODER_FRAME_LEN) - 1)
        {
            if (m_slot == DSDDMRSlot1)
            {
                m_dsdDecoder->m_mbeDecoder1.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                m_voiceOrdinal[0]=int(m_voice1FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady1 = true; // Indicate that a DVSI frame is available
            }
            else if (m_slot == DSDDMRSlot2)
            {
                m_dsdDecoder->m_mbeDecoder2.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                m_voiceOrdinal[1]=int(m_voice2FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady2 = true; // Indicate that a DVSI frame is available
            }
        }
        return;
    }

    // voice frame 2 first half
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_VOCODER_FRAME_LEN / 2);
    if (m_symbolIndex < nextPartOff)
    {
        int mbeIndex = m_symbolIndex - CurOff;

        if (mbeIndex == 0)
        {
            w = rW;
            x = rX;
            y = rY;
            z = rZ;

            memset((void *) m_mbeDVFrame, 0, IN_BYTES(DMR_VOCODER_FRAME_LEN)); // initialize DVSI frame
        }


        m_dsdDecoder->ambe_fr[*w][*x] = (1 & (dibit >> 1)); // bit 1
        m_dsdDecoder->ambe_fr[*y][*z] = (1 & dibit);        // bit 0
        w++;
        x++;
        y++;
        z++;

        storeSymbolDV(m_mbeDVFrame, mbeIndex, dibit); // store dibit for DVSI hardware decoder
        return;
    }

    // EMB first half
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_EMB_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        m_emb_dibits[m_symbolIndex - CurOff] = dibit;
        return;
    }

    // Embedded signaling
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_ES_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        m_voiceEmbSig_dibits[m_symbolIndex - CurOff] = dibit;
        return;
    }

    // EMB second half
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_EMB_PART_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        m_emb_dibits[m_symbolIndex + IN_DIBITS(DMR_EMB_PART_LEN) - CurOff] = dibit;

        if (m_symbolIndex == nextPartOff - 1)
        {
            if ((m_slot == DSDDMRSlot1) && (m_voice1FrameCount > 0) && (m_voice1FrameCount < DMR_VOX_SUPERFRAME_LEN))
            {
                if (processEMB())
                {
                    if (processVoiceEmbeddedSignalling(m_voice1EmbSig_dibitsIndex, m_voice1EmbSigRawBits, m_voice1EmbSig_OK, m_slot1Addresses))
                    {
                        textVoiceEmbeddedSignalling(m_slot1Addresses, m_dsdDecoder->m_state.slot0light);
//                        std::cerr << "DSDDMR::processVoiceDibit: "
//                                << " source: " << m_slot1Addresses.m_source
//                                << " target: " << m_slot1Addresses.m_target
//                                << " group: " << m_slot1Addresses.m_group << std::endl;
                    }
                }
            }
            else if ((m_slot == DSDDMRSlot2) && (m_voice2FrameCount > 0) && (m_voice2FrameCount < DMR_VOX_SUPERFRAME_LEN))
            {
                if (processEMB())
                {
                    if (processVoiceEmbeddedSignalling(m_voice2EmbSig_dibitsIndex, m_voice2EmbSigRawBits, m_voice2EmbSig_OK, m_slot2Addresses))
                    {
                        textVoiceEmbeddedSignalling(m_slot2Addresses, m_dsdDecoder->m_state.slot1light);
//                        std::cerr << "DSDDMR::processVoiceDibit: "
//                                << " source: " << m_slot2Addresses.m_source
//                                << " target: " << m_slot2Addresses.m_target
//                                << " group: " << m_slot2Addresses.m_group << std::endl;
                    }
                }
            }
        }
        return;
    }

    // voice frame 2 second half
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_VOCODER_FRAME_LEN / 2);
    if (m_symbolIndex < nextPartOff)
    {
        int mbeIndex = m_symbolIndex - (CurOff - IN_DIBITS(DMR_VOCODER_FRAME_LEN / 2));


        m_dsdDecoder->ambe_fr[*w][*x] = (1 & (dibit >> 1)); // bit 1
        m_dsdDecoder->ambe_fr[*y][*z] = (1 & dibit);        // bit 0
        w++;
        x++;
        y++;
        z++;

        storeSymbolDV(m_mbeDVFrame, mbeIndex, dibit); // store dibit for DVSI hardware decoder

        if (mbeIndex == IN_DIBITS(DMR_VOCODER_FRAME_LEN) - 1)
        {
            if (m_slot == DSDDMRSlot1)
            {
                m_dsdDecoder->m_mbeDecoder1.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                memcpy(m_dsdDecoder->m_mbeDVFrame1, m_mbeDVFrame, IN_BYTES(DMR_VOCODER_FRAME_LEN));
                m_voiceOrdinal[0]=int(m_voice1FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady1 = true; // Indicate that a DVSI frame is available
            }
            else if (m_slot == DSDDMRSlot2)
            {
                m_dsdDecoder->m_mbeDecoder2.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                memcpy(m_dsdDecoder->m_mbeDVFrame2, m_mbeDVFrame, IN_BYTES(DMR_VOCODER_FRAME_LEN));
                m_voiceOrdinal[1]=int(m_voice2FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady2 = true; // Indicate that a DVSI frame is available
            }
        }
        return;
    }

    // voice frame 3
    CurOff = nextPartOff;
    nextPartOff += IN_DIBITS(DMR_VOCODER_FRAME_LEN);
    if (m_symbolIndex < nextPartOff)
    {
        int mbeIndex = m_symbolIndex - CurOff;


        if (mbeIndex == 0)
        {
            w = rW;
            x = rX;
            y = rY;
            z = rZ;

            if (m_slot == DSDDMRSlot1) {
                memset((void *) m_dsdDecoder->m_mbeDVFrame1, 0, IN_BYTES(DMR_VOCODER_FRAME_LEN)); // initialize DVSI frame 1
            } else {
                memset((void *) m_dsdDecoder->m_mbeDVFrame2, 0, IN_BYTES(DMR_VOCODER_FRAME_LEN)); // initialize DVSI frame 2
            }
        }

        m_dsdDecoder->ambe_fr[*w][*x] = (1 & (dibit >> 1)); // bit 1
        m_dsdDecoder->ambe_fr[*y][*z] = (1 & dibit);        // bit 0
        w++;
        x++;
        y++;
        z++;

        if (m_slot == DSDDMRSlot1) {
            storeSymbolDV(m_dsdDecoder->m_mbeDVFrame1, mbeIndex, dibit); // store dibit for DVSI hardware decoder
        } else { // it does not matter if CACH is undefined as it will be aborted later
            storeSymbolDV(m_dsdDecoder->m_mbeDVFrame2, mbeIndex, dibit); // store dibit for DVSI hardware decoder
        }

        if (mbeIndex == IN_DIBITS(DMR_VOCODER_FRAME_LEN) - 1)
        {
            if (m_slot == DSDDMRSlot1)
            {
                m_dsdDecoder->m_mbeDecoder1.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                m_voiceOrdinal[0]=int(m_voice1FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady1 = true; // Indicate that a DVSI frame is available
            }
            else if (m_slot == DSDDMRSlot2)
            {
                m_dsdDecoder->m_mbeDecoder2.processFrame(0, m_dsdDecoder->ambe_fr, 0);
                m_voiceOrdinal[1]=int(m_voice2FrameCount)*3+(m_symbolIndex<48?0:(m_symbolIndex<108?1:2));
                m_dsdDecoder->m_mbeDVReady2 = true; // Indicate that a DVSI frame is available
            }
        }
        return;
    }
}

void DSDDMR::decodeCACH(unsigned char *cachBits)
{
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
    }
    m_cachOK = true;

    if (m_continuation)
    {
        m_slot = (DSDDMRSlot) (((int) m_slot + 1) % 2);
//        std::cerr << "DSDDMR::decodeCACH: cach: " << " CC:"
//                << " at: " << m_cachSymbolIndex
//                << " slot: " << ((int) m_slot) << std::endl;
        m_continuation = false;
        m_cachSymbolIndex = 0; // restart counting
    }
    else
    {
        // Hamming (7,4) decode and store results if successful
        if (m_hamming_7_4.decode(cachBits)) // positive CACH information
        {
            unsigned int slotIndex = cachBits[1] & 1;
            m_dsdDecoder->m_state.currentslot = slotIndex; // FIXME: remove this when done with new voice processing

            if (slotIndex)
            {
                m_slotText = m_dsdDecoder->m_state.slot1light;
                m_dsdDecoder->m_state.slot0light[0] = ((cachBits[0] & 1) ? '*' : '.'); // the activity indicator is shifted by one slot
            }
            else
            {
                m_slotText = m_dsdDecoder->m_state.slot0light;
                m_dsdDecoder->m_state.slot1light[0] = ((cachBits[0] & 1) ? '*' : '.'); // the activity indicator is shifted by one slot
            }

            m_slot = (DSDDMRSlot) slotIndex;
            m_lcss = 2*cachBits[2] + cachBits[3];

//            std::cerr << "DSDDMR::decodeCACH: cach: " << " OK: at: " << m_cachSymbolIndex << " Slot: " << (int) cachBits[1] << " LCSS: " << (int) m_lcss << std::endl;

            m_cachSymbolIndex = 0; // restart counting
        }
        else
        {
            m_slot = DSDDMRSlotUndefined;
            m_cachOK = false;
//            std::cerr << "DSDDMR::decodeCACH: cach: " << " KO: at: " << m_cachSymbolIndex << std::endl;
        }
    }
}

void DSDDMR::processSlotTypePDU()
{
    m_validDataType=-1;
    if (m_slot < DSDDMRSlotUndefined) {
        m_info[m_slot].valid=false; m_info[m_slot].contextValid=false;
        m_info[m_slot].contextValid=false; // data/header/terminator is a call boundary
        m_info[m_slot].privacy=-1;
    }

    unsigned char slotTypeBits[DMR_SLOT_TYPE_PART_LEN * 2];

    for (int i = 0; i < DMR_SLOT_TYPE_PART_LEN; i++)
    {
        slotTypeBits[2*i]     = (m_slotTypePDU_dibits[i] >> 1) & 1;
        slotTypeBits[2*i + 1] = m_slotTypePDU_dibits[i] & 1;
    }

    if (m_golay_20_8.decode(slotTypeBits))
    {
        m_colorCode = (slotTypeBits[0] << 3) + (slotTypeBits[1] << 2) + (slotTypeBits[2] << 1) + slotTypeBits[3];
        sprintf(&m_slotText[1], "%02d ", m_colorCode);

        unsigned int dataType = (slotTypeBits[4] << 3) + (slotTypeBits[5] << 2) + (slotTypeBits[6] << 1) + slotTypeBits[7];

        m_validDataType=dataType;
        if (dataType >= DMR_TYPES_COUNT)
        {
            m_dataType = DSDDMRDataReserved;
            memcpy(&m_slotText[4], "RES", 3);
        }
        else
        {
            m_dataType = (DSDDMRDataTYpe) dataType;
            memcpy(&m_slotText[4], m_slotTypeText[dataType], 3);
        }

//        std::cerr << "DSDDMR::processSlotTypePDU OK: CC: " << (int) m_colorCode << " DT: " << dataType << std::endl;
    }
    else
    {
        memcpy(&m_slotText[1], "-- UNK", 6);
//        std::cerr << "DSDDMR::processSlotTypePDU KO" << std::endl;
    }
}

bool DSDDMR::processEMB()
{
    unsigned char embBits[DMR_EMB_PART_LEN * 2];

    for (int i = 0; i < DMR_EMB_PART_LEN; i++)
    {
        embBits[2*i]     = (m_emb_dibits[i] >> 1) & 1;
        embBits[2*i + 1] = m_emb_dibits[i] & 1;
    }

    if (m_qr_16_7_6.decode(embBits))
    {
        m_colorCode = (embBits[0] << 3) + (embBits[1] << 2) + (embBits[2] << 1) + embBits[3];
        sprintf(&m_slotText[1], "%02d", m_colorCode);
        m_slotText[3] = ' ';
        m_lcss = (embBits[5] << 1) + embBits[6];
        if (m_slot < DSDDMRSlotUndefined) {
            auto& info = m_info[m_slot];
            if(info.contextValid && info.contextColor!=m_colorCode) {
                // New color cannot inherit IDs/permission from the previous LC.
                info.valid=false;info.contextValid=false;
            }
            info.colorCode = m_colorCode;
            // PI is sticky within a superframe; the last validated SO is sticky
            // across auxiliary LC. Auxiliary payload byte 2 is NOT service options.
            if(embBits[4])info.embPrivacy=1;
            else if(info.embPrivacy<0)info.embPrivacy=0;
            info.lastPI=embBits[4];
            info.privacy = ((info.auxiliary ? info.embPrivacy : info.lastPI)==1 || info.protectedLc) ? 1 : 0;
            // LC validity is independent of privacy. The engine owns the mute gate.
            // Keep the protected-LC latch above even during the diagnostic override.
        }
        return true;
    }
    else
    {
        ++m_signalingFailures;
        if (m_slot < DSDDMRSlotUndefined) {
            m_info[m_slot].valid=false; m_info[m_slot].contextValid=false;
            m_info[m_slot].privacy=-1;
        }
        return false;
    }
}

bool DSDDMR::processVoiceEmbeddedSignalling(int& voiceEmbSig_dibitsIndex,
        unsigned char *voiceEmbSigRawBits,
        bool& voiceEmbSig_OK,
        DMRAddresses& addresses)
{
    if (m_lcss != SingleLC_FirstCSBK) // skip RC
    {
        if (m_lcss == FirstLC) {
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
        if (voiceEmbSig_dibitsIndex == 16*4) // BPTC matrix collected
        {
            memcpy(m_rawLc,voiceEmbSigRawBits,128);
            // Preserve original bits for independent evidence. The radius-three
            // helper leaves uncorrectable input unchanged; existing row/FEC,
            // column parity, LC checksum and privacy/identity gates still apply.
            zare::correctDmrBptc(voiceEmbSigRawBits);
            if (m_hamming_16_11_4.decode(voiceEmbSigRawBits, 0, 7))
            {
                // ETSI B.2.1/B.3.11: 72 LC bits, then checksum bits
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
                bool parity=true;int parityErrors=0, parityColumn=-1;
                for (int col=0; col<16; ++col) {
                    unsigned char p=0;
                    for (int row=0; row<8; ++row) p ^= voiceEmbSigRawBits[row*16+col];
                    if (p) {parity=false;++parityErrors;parityColumn=col;}
                }
                // All seven data/checksum rows passed SECDED above.
                // one remaining column syndrome identifies a correctable bit
                // in the unprotected final parity row. Correct at most one;
                // checksum failure, multiple syndromes or failed rows reject.
                // Same BPTC code and correction bound on BS/MS/direct bursts.
                if(parityErrors==1 && sum%31==expected) {
                    voiceEmbSigRawBits[112+parityColumn]^=1;
                    parity=true;
                }
                if (!parity || sum%31 != expected) {
                    ++m_checksumFailures;
                    if (m_slot < DSDDMRSlotUndefined) { m_info[m_slot].valid=false; m_info[m_slot].contextValid=false; }
                    return false;
                }
                const unsigned int flco=bytes[0]&0x3f;
                if (m_slot >= DSDDMRSlotUndefined) return false;
                auto& info=m_info[m_slot];
                const bool standard=bytes[1]==0 && !(bytes[0]&0x80);
                // Motorola FID 0x10 FLCO0 carries the same group/source fields.
                // Headerless protected Motorola private voice is gated in DmrEngine.
                const bool motorolaGroup=bytes[1]==0x10 && !(bytes[0]&0x80) && flco==0;
                const bool headerlessPrivate = bytes[1]==0x10 && !(bytes[0]&0x80) &&
                    flco==3 && (bytes[2]&0x40);
                const bool voice=(standard && (flco==0 || flco==3)) || motorolaGroup || headerlessPrivate;
                const bool auxiliary=standard && flco>=4 && flco<=8;
                if(voice) {
                    info.valid=true;info.contextValid=true;info.auxiliary=false;
                    info.headerlessPrivate = headerlessPrivate;
                    info.voiceSuperframe=info.superframe;info.contextColor=info.colorCode;
                    ++info.voiceGeneration;
                    info.protectedLc=(bytes[2]&0x40)!=0;
                    info.privacy=(info.protectedLc || info.lastPI==1) ? 1 :
                        (info.lastPI==0 ? 0 : -1);
                    info.group=flco==0;
                    info.source=(bytes[6]<<16)|(bytes[7]<<8)|bytes[8];
                    info.target=(bytes[3]<<16)|(bytes[4]<<8)|bytes[5];
                } else if(auxiliary && info.contextValid &&
                          info.superframe-info.voiceSuperframe<=6 &&
                          info.contextColor==info.colorCode && info.embPrivacy>=0) {
                    // ETSI TS102361-2 5.2.1.2: alias/GPS may replace voice LC.
                    // A checksum-valid auxiliary block can continue, never establish
                    // or renew, a recently validated same-color call.
                    info.valid=true;info.auxiliary=true;
                    info.privacy=(info.protectedLc || info.embPrivacy==1) ? 1 : 0;
                } else {
                    info.valid=false;info.contextValid=false;
                }
                memcpy(info.lc,bytes,9);
                ++info.generation;
                addresses.m_group=info.group;
                addresses.m_source=info.source;
                addresses.m_target=info.target;
                return true; // we have a result
            }
            else
            {
                std::cerr << "DSDDMR::processVoiceEmbeddedSignalling: decode error" << std::endl;
                voiceEmbSig_OK = false;
                ++m_signalingFailures;
                if (m_slot < DSDDMRSlotUndefined) { m_info[m_slot].valid=false; m_info[m_slot].contextValid=false; }
            }
        }
    }

    return false; // no result yet or KO
}

void DSDDMR::storeSymbolDV(unsigned char *mbeFrame, int dibitindex, unsigned char dibit, bool invertDibit)
{
    if (m_dsdDecoder->m_mbelibEnable)
    {
        return;
    }

    if (invertDibit)
    {
        dibit = DSDcc::DSDSymbol::invert_dibit(dibit);
    }

    mbeFrame[dibitindex/4] |= (dibit << (6 - 2*(dibitindex % 4)));
}

void DSDDMR::textVoiceEmbeddedSignalling(DMRAddresses& addresses, char *slotText)
{
    sprintf(&slotText[8],  "%08u", addresses.m_source);
    sprintf(&slotText[18], "%08u", addresses.m_target);
    slotText[16] = '>';

    if (addresses.m_group) {
        slotText[17] = 'G';
    } else {
        slotText[17] = 'U';
    }
}

const char *DSDDMR::getSlot0Text() const
{
    return m_dsdDecoder->m_state.slot0light;
}

const char *DSDDMR::getSlot1Text() const
{
    return m_dsdDecoder->m_state.slot1light;
}

unsigned char DSDDMR::getColorCode() const
{
    return m_dsdDecoder->m_state.ccnum;
}

} // namespace DSDcc

