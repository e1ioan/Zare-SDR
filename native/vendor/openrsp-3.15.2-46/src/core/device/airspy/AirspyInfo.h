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

// Airspy R2 / Mini (hwVer kHwAirspy, OPENRSP_EXTRA_DEVICES builds): what an embedding client (the
// web client, which runs the service in its own process) reads about the open receiver, and the
// settings the API has no field for.
//
// The API parameters an Airspy uses:
//   devParams.fsFreq.fsHz           any rate from 10 kHz up to the highest the device offers
//                                   (R2: 10 and 2.5 MS/s, Mini: 6 and 3 MS/s, as the firmware
//                                   lists them):
//                                   the device runs at the lowest of its rates at or above fsHz
//                                   and the driver resamples to fsHz when they differ
//   devParams.ppm                   frequency correction of the tuning (fractional ppm allowed)
//   tunerParams.rfFreq.rfHz         centre frequency, 24 - 1800 MHz (HF through an upconverter
//                                   such as the SpyVerter, set in the client)
//   tunerParams.gain.LNAstate       gain step 0 .. numGains - 1, 0 = the highest gain: the
//                                   linearity (default) or sensitivity gain index numGains - 1 - s
//                                   of libairspy (see setGainMode)
//   tunerParams.gain.gRdB           not used
//   tunerParams.bwType              not used (the firmware sets the IF filter for the rate)
//   ctrlParams.agc.enable           != AGC_DISABLE: the LNA and mixer AGC on, the VGA at the step's
//                                   own VGA value
//   ctrlParams.decimation           as on an RSP (enable, factor 2 - 32, wideBandSignal), after
//                                   the resampling
//   rsp1aTunerParams.biasTEnable    bias-T (Update reason Update_Rsp1a_BiasTControl)
// Outputs: tunerParams.gain.gainVals.curr = the gain step index (numGains - 1 - s, 0 while the AGC
// runs), min = 0, max = numGains - 1; a GainChange event with currGain when it changes.
#pragma once

#include <cstdint>

namespace sdrplay {
namespace device {
namespace airspy {

enum class Board : int { Unknown = 0, R2, Mini };
enum class GainMode : int { Linearity = 0, Sensitivity = 1 };

struct Info {
    bool open = false;               // an Airspy is selected
    Board board = Board::Unknown;
    const char *boardName = "";      // "Airspy R2", "Airspy Mini", "Airspy"
    char version[64] = {};           // the firmware's version string
    char serial[32] = {};            // part ID / serial number, hex
    int numRates = 0;                // the device's own rates (Hz), descending
    std::uint32_t rates[8] = {};
    double maxFsHz = 0;              // the highest rate (rates[0])
    int numGains = 22;               // gain steps (LNAstate 0 .. numGains - 1)
    GainMode gainMode = GainMode::Linearity;
    double tunerMinHz = 24e6;
    double tunerMaxHz = 1800e6;
    bool agc = false;                // the LNA and mixer AGC are on
    int gainStep = 0;                // LNAstate now
    double fsHz = 0;                 // the stream's rate now (after resampling)
    double deviceFsHz = 0;           // the device's rate now
    bool packing = false;            // 12-bit packed transfers
};

// The selected Airspy (open == false when none is).
Info info();

// Applies at the next Init or Update (any reason) of the device.
void setGainMode(GainMode mode);
GainMode gainMode();

} // namespace airspy
} // namespace device
} // namespace sdrplay
