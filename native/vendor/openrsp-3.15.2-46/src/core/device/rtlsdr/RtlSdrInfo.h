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

// RTL-SDR (hwVer kHwRtlSdr, OPENRSP_EXTRA_DEVICES builds): what an embedding client (the web
// client, which runs the service in its own process) reads about the open receiver, and the
// settings the API has no field for.
//
// The API parameters an RTL-SDR uses:
//   devParams.fsFreq.fsHz           sample rate: 225001 - 300000 or 900001 - 3200000 Hz
//                                   (2400000 is the highest without lost samples on most hosts)
//   devParams.ppm                   frequency correction (fractional ppm allowed)
//   tunerParams.rfFreq.rfHz         centre frequency; below the tuner's range, direct sampling
//                                   (see DirectSampling) or the Blog V4's upconverter is used
//   tunerParams.bwType              tuner IF filter (R820T / R828D, E4000), kHz
//   tunerParams.gain.LNAstate       gain step, 0 = the tuner's highest gain; state s is
//                                   Info::gainsTenthDb[numGains - 1 - s]
//   tunerParams.gain.gRdB           not used
//   ctrlParams.agc.enable           != AGC_DISABLE: the tuner's own gain control
//   ctrlParams.decimation           as on an RSP (enable, factor 2 - 32, wideBandSignal)
//   rsp1aTunerParams.biasTEnable    bias-T (GPIO 0; Update reason Update_Rsp1a_BiasTControl)
// Outputs: tunerParams.gain.gainVals.curr / min / max = the tuner gain in dB (0 while the tuner's
// own gain control runs), and a GainChange event with currGain when it changes.
#pragma once

#include <cstdint>

namespace sdrplay {
namespace device {
namespace rtlsdr {

enum class Tuner : int { Unknown = 0, E4000, FC0012, FC0013, FC2580, R820T, R828D };

// Direct sampling: the RTL2832U's ADC takes the antenna input itself (HF on the Blog V3's Q input,
// or a modified dongle). Auto: the Q input below the tuner's lowest frequency, except on the Blog V4,
// whose upconverter covers HF.
enum class DirectSampling : int { Auto = -1, Off = 0, I = 1, Q = 2 };

struct Info {
    bool open = false;               // an RTL-SDR is selected
    Tuner tuner = Tuner::Unknown;
    const char *tunerName = "";      // "Rafael Micro R820T", ...
    const char *deviceName = "";     // librtlsdr's name for its USB IDs
    char manufacturer[64] = {};      // USB strings (the Blog V3 / V4 set them in the EEPROM)
    char product[64] = {};
    bool blogV4 = false;             // RTL-SDR Blog V4 (R828D, HF upconverter)
    bool blogV4L = false;            // RTL-SDR Blog V4 Lite
    int numGains = 0;                // gain steps (LNAstate 0 .. numGains - 1); 0 or 1: no manual gain
    int gainsTenthDb[32] = {};       // ascending, tenths of a dB
    double tunerMinHz = 0;           // the tuner's own range (without direct sampling)
    double tunerMaxHz = 0;
    double minHz = 0;                // lowest frequency reachable (upconverter or direct sampling)
    double maxFsHz = 3200000;        // highest sample rate
    double maxStableFsHz = 2400000;  // highest without lost samples on most hosts
    bool upconverter = false;        // HF through the Blog V4's upconverter (below 28.8 MHz)
    int directSamplingActive = 0;    // 0 off, 1 I input, 2 Q input (now)
    bool tunerAgc = false;           // the tuner's own gain control is on
    double gainDb = 0;               // tuner gain now (0 while tunerAgc)
    double fsHz = 0;                 // exact sample rate now
};

// The selected RTL-SDR (open == false when none is).
Info info();

// The model's name once the dongle is recognised by its USB strings ("RTL-SDR Blog V4",
// "RTL-SDR Blog V4 Lite"); nullptr for any other.
inline const char *modelName(const Info &i)
{
    return i.blogV4L ? "RTL-SDR Blog V4 Lite" : i.blogV4 ? "RTL-SDR Blog V4" : nullptr;
}

// Applies at the next Init or Update (any reason) of the device.
void setDirectSampling(DirectSampling mode);
DirectSampling directSampling();

// Valid RTL2832U resampler rate.
constexpr bool validSampleRate(double fs)
{
    return (fs > 225000 && fs <= 300000) || (fs > 900000 && fs <= 3200000);
}

} // namespace rtlsdr
} // namespace device
} // namespace sdrplay
