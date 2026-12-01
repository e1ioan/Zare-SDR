// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "../../common/speech_unit.h"
#include <memory>

namespace zare {
// One instance per speech session; no DMR protocol, RF, or key dependencies.
// Caller owns ordered admission and final playback currency checks.
class DmrCodec {
public:
    DmrCodec();
    ~DmrCodec();
    DmrCodec(const DmrCodec&)=delete;
    DmrCodec& operator=(const DmrCodec&)=delete;
    void reset();
    speech::Result decode(const speech::Unit& unit);
private:
    struct State;
    std::unique_ptr<State> state;
};
}
