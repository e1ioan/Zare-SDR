// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../../../../native/balloon/discovery.h"
#include "../../../../../native/horus/horus_modem.h"
#include "../../../../../native/wenet/wenet_modem.h"
extern "C" {
#include "../../../../../native/ssdv/vendor/ssdv.h"
}
namespace sdr::signal_id {
struct BalloonProof {
  unsigned kind = 0;
  uint64_t through = 0;
  bool image = false;
};
class BalloonProbes {
  std::array<std::unique_ptr<balloon::WenetModem>, 2> wenet{};
  std::unique_ptr<balloon::HorusModem> horus;

public:
  std::array<BalloonProof, 12> proofs{};
  unsigned count = 0;
  BalloonProbes(unsigned rate, int64_t offset, unsigned span, unsigned width) {
    for (unsigned i = 0; i < 3; ++i) {
      balloon::WenetConfig config{static_cast<balloon::WenetProfile>(i), rate,
                                  double(offset), double(span)};
      if (width < (i == 0   ? 420000u
                   : i == 1 ? 350000u
                            : 16000u) ||
          !balloon::eligible(config, i))
        continue;
      if (i == 2)
        horus = std::make_unique<balloon::HorusModem>(config);
      else
        wenet[i] = std::make_unique<balloon::WenetModem>(config);
    }
  }
  void reset(uint64_t at) {
    for (auto &w : wenet)
      if (w)
        w->gap(at);
    if (horus)
      horus->gap(at);
    count = 0;
  }
  void process(const cf32 *iq, const BlockMeta &m) {
    count = 0;
    for (unsigned i = 0; i < 3; ++i) {
      if (i == 2) {
        if (!horus)
          continue;
        horus->push(iq, m.count, m.first);
      } else {
        if (!wenet[i])
          continue;
        wenet[i]->push(iq, m.count, m.first);
      }
      balloon::WenetPacket pkt;
      while (i == 2 ? horus->pop(pkt) : wenet[i]->pop(pkt)) {
        if (count >= proofs.size())
          throw std::runtime_error("Signal ID balloon proof capacity");
        // The transport CRC has already passed. The image validator mutates
        // only this private packet.
        bool image = false;
        if (i != 2 && pkt.bytes[0] == 0x55 &&
            (pkt.bytes[1] == 0x66 || pkt.bytes[1] == 0x67)) {
          int corrections = 0;
          image = ssdv_dec_is_packet(pkt.bytes.data(), pkt.bytes.size(),
                                     &corrections) == SSDV_OK;
        }
        unsigned kind = i == 2 ? (pkt.bytes[255] == 22 ? 2 : 3) : i;
        proofs[count++] = {kind, pkt.throughSample, image};
      }
    }
  }
};
} // namespace sdr::signal_id
