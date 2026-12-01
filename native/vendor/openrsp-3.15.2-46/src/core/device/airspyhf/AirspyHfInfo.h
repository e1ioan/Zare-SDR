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

// Airspy HF+ Discovery / Dual Port (hwVer kHwAirspyHf, OPENRSP_EXTRA_DEVICES builds): what an
// embedding client (the web client, which runs the service in its own process) reads about the open
// receiver, and the settings the API has no field for.
//
// The API parameters an Airspy HF+ uses:
//   devParams.fsFreq.fsHz           any rate up to the highest the device offers (as the firmware
//                                   lists them, e.g. 912, 768, 456, 384, 256, 192 kS/s): the device
//                                   runs at the lowest of its rates at or above fsHz and the driver
//                                   resamples to fsHz when they differ
//   devParams.ppm                   frequency correction (fractional ppm allowed; the calibration
//                                   stored in the device is not changed)
//   tunerParams.rfFreq.rfHz         centre frequency: HF up to 31 MHz, VHF 60 - 260 MHz
//   tunerParams.gain.LNAstate       attenuator step 0 .. numGains - 1 (0 = none, 6 dB each; the
//                                   device's own step list)
//   tunerParams.gain.gRdB           not used
//   tunerParams.bwType              not used
//   ctrlParams.agc.enable           != AGC_DISABLE: the HF AGC on (threshold per setAgcThreshold)
//   ctrlParams.decimation           as on an RSP, after the resampling
//   rsp1aTunerParams.biasTEnable    bias-T where the device has one (Update_Rsp1a_BiasTControl)
// Outputs: tunerParams.gain.gainVals.curr = minus the attenuation in dB (0 while the AGC runs),
// min = minus the largest attenuation, max = 0; a GainChange event with currGain when it changes.
#pragma once

#include <cstdint>

namespace sdrplay {
namespace device {
namespace airspyhf {

struct Info {
    bool open = false;               // an Airspy HF+ is selected
    char version[64] = {};           // the firmware's version string
    char serial[32] = {};            // serial number, hex
    int numRates = 0;                // the device's own rates (Hz), descending
    std::uint32_t rates[16] = {};
    double maxFsHz = 0;
    int numGains = 0;                // attenuator steps (LNAstate 0 .. numGains - 1)
    float attDb[16] = {};            // attenuation of each step, dB
    int biasTees = 0;                // bias-T outputs the device has
    bool preamp = false;             // the HF LNA (+6 dB, compensated in the DSP) is on
    bool agc = false;
    bool agcHighThreshold = false;
    bool lowIf = false;              // the rate now is a low-IF one (the library DSP shifts it)
    double fsHz = 0;                 // the stream's rate now (after resampling)
    double deviceFsHz = 0;           // the device's rate now
};

// The selected Airspy HF+ (open == false when none is).
Info info();

// Apply at the next Init or Update (any reason) of the device.
void setPreamp(bool on);
void setAgcThreshold(bool high);

} // namespace airspyhf
} // namespace device
} // namespace sdrplay
