// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 the OpenRSP authors
//
// This file is part of OpenRSP.
//
// OpenRSP is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License as published by the Free Software Foundation, either version 3
// of the License, or (at your option) any later version.
//
// OpenRSP is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
// even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License along with OpenRSP. If
// not, see <https://www.gnu.org/licenses/>.

#include "core/device/Models.h"

namespace sdrplay {
namespace device {

namespace {
const ModelInfo kModels[] = {
    {kPidRsp1, kHwRsp1, "RSP1", true},
    {kPidRsp1A, kHwRsp1A, "RSP1A", true},
    {kPidRsp2, kHwRsp2, "RSP2", true},
    {kPidRspDuo, kHwRspDuo, "RSPduo", true},
    {kPidRspDx, kHwRspDx, "RSPdx", true},
    {kPidRsp1B, kHwRsp1B, "RSP1B", true},
    {kPidRspDxR2, kHwRspDxR2, "RSPdxR2", true},
};
#if OPENRSP_EXTRA_DEVICES
const ModelInfo kRtlSdr = {0, kHwRtlSdr, "RTL-SDR", true};
const ModelInfo kAirspy = {0x60a1, kHwAirspy, "Airspy", true};
const ModelInfo kAirspyHf = {0x800c, kHwAirspyHf, "Airspy HF+", true};

struct UsbId {
    std::uint16_t vid;
    std::uint16_t pid;
    const char *name;
};

// Airspy receivers: the R2 and the Mini share one ID (the firmware's version string tells them apart).
const UsbId kAirspyDevices[] = {
    {0x1d50, 0x60a1, "Airspy R2 / Mini"},
    {0x03eb, 0x800c, "Airspy HF+"},
};

// RTL2832U receivers (librtlsdr's list of known devices).
const UsbId kRtlDevices[] = {
    {0x0bda, 0x2832, "Generic RTL2832U"},
    {0x0bda, 0x2838, "Generic RTL2832U OEM"},
    {0x0413, 0x6680, "DigitalNow Quad DVB-T PCI-E card"},
    {0x0413, 0x6f0f, "Leadtek WinFast DTV Dongle mini D"},
    {0x0458, 0x707f, "Genius TVGo DVB-T03 USB dongle (Ver. B)"},
    {0x0ccd, 0x00a9, "Terratec Cinergy T Stick Black (rev 1)"},
    {0x0ccd, 0x00b3, "Terratec NOXON DAB/DAB+ USB dongle (rev 1)"},
    {0x0ccd, 0x00b4, "Terratec Deutschlandradio DAB Stick"},
    {0x0ccd, 0x00b5, "Terratec NOXON DAB Stick - Radio Energy"},
    {0x0ccd, 0x00b7, "Terratec Media Broadcast DAB Stick"},
    {0x0ccd, 0x00b8, "Terratec BR DAB Stick"},
    {0x0ccd, 0x00b9, "Terratec WDR DAB Stick"},
    {0x0ccd, 0x00c0, "Terratec MuellerVerlag DAB Stick"},
    {0x0ccd, 0x00c6, "Terratec Fraunhofer DAB Stick"},
    {0x0ccd, 0x00d3, "Terratec Cinergy T Stick RC (Rev.3)"},
    {0x0ccd, 0x00d7, "Terratec T Stick PLUS"},
    {0x0ccd, 0x00e0, "Terratec NOXON DAB/DAB+ USB dongle (rev 2)"},
    {0x1554, 0x5020, "PixelView PV-DT235U(RN)"},
    {0x15f4, 0x0131, "Astrometa DVB-T/DVB-T2"},
    {0x15f4, 0x0133, "HanfTek DAB+FM+DVB-T"},
    {0x185b, 0x0620, "Compro Videomate U620F"},
    {0x185b, 0x0650, "Compro Videomate U650F"},
    {0x185b, 0x0680, "Compro Videomate U680F"},
    {0x1b80, 0xd393, "GIGABYTE GT-U7300"},
    {0x1b80, 0xd394, "DIKOM USB-DVBT HD"},
    {0x1b80, 0xd395, "Peak 102569AGPK"},
    {0x1b80, 0xd397, "KWorld KW-UB450-T USB DVB-T Pico TV"},
    {0x1b80, 0xd398, "Zaapa ZT-MINDVBZP"},
    {0x1b80, 0xd39d, "SVEON STV20 DVB-T USB & FM"},
    {0x1b80, 0xd3a4, "Twintech UT-40"},
    {0x1b80, 0xd3a8, "ASUS U3100MINI_PLUS_V2"},
    {0x1b80, 0xd3af, "SVEON STV27 DVB-T USB & FM"},
    {0x1b80, 0xd3b0, "SVEON STV21 DVB-T USB & FM"},
    {0x1d19, 0x1101, "Dexatek DK DVB-T Dongle (Logilink VG0002A)"},
    {0x1d19, 0x1102, "Dexatek DK DVB-T Dongle (MSI DigiVox mini II V3.0)"},
    {0x1d19, 0x1103, "Dexatek Technology Ltd. DK 5217 DVB-T Dongle"},
    {0x1d19, 0x1104, "MSI DigiVox Micro HD"},
    {0x1f4d, 0xa803, "Sweex DVB-T USB"},
    {0x1f4d, 0xb803, "GTek T803"},
    {0x1f4d, 0xc803, "Lifeview LV5TDeluxe"},
    {0x1f4d, 0xd286, "MyGica TD312"},
    {0x1f4d, 0xd803, "PROlectrix DV107669"},
};

const std::uint16_t kExtraVids[] = {0x0bda, 0x0413, 0x0458, 0x0ccd, 0x1554, 0x15f4, 0x185b,
                                    0x1b80, 0x1d19, 0x1f4d, 0x1d50, 0x03eb};
#endif
} // namespace

const ModelInfo *modelByPid(std::uint16_t pid)
{
    for (const auto &m : kModels)
        if (m.pid == pid) return &m;
    return nullptr;
}

const ModelInfo *modelByHwVer(std::uint8_t hwVer)
{
    for (const auto &m : kModels)
        if (m.hwVer == hwVer) return &m;
#if OPENRSP_EXTRA_DEVICES
    if (hwVer == kHwRtlSdr) return &kRtlSdr;
    if (hwVer == kHwAirspy) return &kAirspy;
    if (hwVer == kHwAirspyHf) return &kAirspyHf;
#endif
    return nullptr;
}

const ModelInfo *modelByUsbId(std::uint16_t vid, std::uint16_t pid)
{
    if (vid == kSdrplayVid) return modelByPid(pid);
#if OPENRSP_EXTRA_DEVICES
    if (vid == 0x1d50 && pid == 0x60a1) return &kAirspy;
    if (vid == 0x03eb && pid == 0x800c) return &kAirspyHf;
    if (extraDeviceName(vid, pid)) return &kRtlSdr;
#endif
    return nullptr;
}

const char *extraDeviceName(std::uint16_t vid, std::uint16_t pid)
{
#if OPENRSP_EXTRA_DEVICES
    for (const auto &d : kRtlDevices)
        if (d.vid == vid && d.pid == pid) return d.name;
    for (const auto &d : kAirspyDevices)
        if (d.vid == vid && d.pid == pid) return d.name;
#else
    (void)vid;
    (void)pid;
#endif
    return nullptr;
}

const std::uint16_t *extraDeviceVids(int *count)
{
#if OPENRSP_EXTRA_DEVICES
    if (count) *count = static_cast<int>(sizeof kExtraVids / sizeof kExtraVids[0]);
    return kExtraVids;
#else
    if (count) *count = 0;
    return nullptr;
#endif
}

const ModelInfo *allModels(int *count)
{
    if (count) *count = static_cast<int>(sizeof kModels / sizeof kModels[0]);
    return kModels;
}

} // namespace device
} // namespace sdrplay
