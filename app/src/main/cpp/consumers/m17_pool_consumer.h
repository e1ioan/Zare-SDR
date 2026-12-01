// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/m17/modem.h"
#include "framed_pool_consumer.h"
namespace sdr {
using M17Output=FramedOutput<m17::Frame>;
using M17PoolConsumer=FramedPoolConsumer<m17::Modem,m17::Frame>;
}
