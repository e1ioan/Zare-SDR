// SPDX-License-Identifier: GPL-3.0-or-later
#include "modem.h"
namespace ysf {
namespace {
constexpr double pi = 3.14159265358979323846;
constexpr int symbolSpacing = 10;
} // namespace
Modem::Modem(uint32_t rate, int offset) : channel_(rate, offset, 6250, 6000),
      dcWeight_(std::abs(offset) <= 6250 ? -std::expm1(-2 * pi * 5 / rate) : 0) {
  // Yaesu v1.02 section 3.2, square-root raised cosine, roll-off 0.2.
  double sum = 0;
  constexpr double a = .2;
  for (int i = 0; i < int(pulse_.size()); i++) {
    double t = (i - 50) / 10.;
    double h = t == 0 ? 1 + a * (4 / pi - 1)
                      : (std::sin(pi * t * (1 - a)) +
                         4 * a * t * std::cos(pi * t * (1 + a))) /
                            (pi * t * (1 - 16 * a * a * t * t));
    pulse_[i] = float(h);
    sum += h;
  }
  for (auto &v : pulse_)
    v /= sum;
  reset(0);
}
void Modem::reset(uint64_t first) {
  origin_ = first;
  tick_ = next_ = lossAt_ = decide_ = 0;
  collected_ = -1;
  best_ = {};
  history_.fill(0);
  disc_.fill(0);
  dc_ = {};
  channel_.reset();
}
Modem::Fit Modem::match(uint64_t t) const {
  double xy = 0, xx = 0, sy = 0, sx = 0, yy = 0;
  for (int i = 0; i < syncSymbols; i++) {
    double x = level((syncWord >> (38 - 2 * i)) & 3);
    double y = history_[(t - 190 + symbolSpacing * i) & 255];
    xy += x * y;
    xx += x * x;
    sx += x;
    sy += y;
    yy += y * y;
  }
  double scale = (xy - sx * sy / 20) / (xx - sx * sx / 20),
         bias = (sy - scale * sx) / 20;
  if (std::abs(scale) < 180 || std::abs(scale) > 1550 || std::abs(bias) > 2300)
    return {};
  double error =
      std::max(0., (yy - bias * sy - scale * xy) / (20 * scale * scale));
  return {error, bias, scale, t};
}
bool Modem::push(std::complex<float> iq, Frame &out) {
  // Remove a carrier at the hardware center before the channel mixer can
  // translate it into the C4FM passband. Track only the narrow DC component.
  if (dcWeight_ != 0) {
    const auto centered = std::complex<double>(iq) - dc_;
    dc_ += dcWeight_ * centered;
    iq = std::complex<float>(centered);
  }
  float hz;
  if (!channel_.push(iq, hz))
    return false;
  const auto t = tick_++, at = t % pulse_.size();
  disc_[at] = hz;
  float value = 0;
  for (unsigned i = 0; i < pulse_.size(); i++)
    value += disc_[(at + pulse_.size() - i) % pulse_.size()] * pulse_[i];
  history_[t & 255] = value;
  if (collected_ >= 0) {
    if (t != next_)
      return false;
    auto d = slice((value - best_.bias) / best_.scale);
    wire_[collected_ / 4] |= d << (6 - 2 * (collected_ % 4));
    ++collected_;
    next_ += symbolSpacing;
    if (collected_ < symbols)
      return false;
    collected_ = -1;
    out = {};
    channel_.position(origin_, best_.tick - 190, pulse_.size(), out);
    best_ = {};
    if (!fich([&](int i) { return dibit(wire_.data() + 5, i); }, out.fields))
      return true;
    if (!out.fields.supported()) {
      out.kind = Reserved;
      return true;
    }
    out.kind = Accepted;
    std::copy_n(wire_.data() + 30, 90, out.payload.begin());
    out.channels = decodeChannels(out.fields, out.payload.data());
    lossAt_ = t + 7200; // 150 ms from the last valid frame end.
    return true;
  }
  if (lossAt_ && t >= lossAt_ && !decide_) {
    lossAt_ = 0;
    out = {};
    out.kind = Lost;
    channel_.position(origin_, t, pulse_.size(), out);
    return true;
  }
  if (t < 190)
    return false;
  // Cheap rejection using antipodal sync signs from the strongest dibits. The
  // final correlation refits both DC offset and scale, including inverted and
  // narrow C4FM.
  const double a = history_[(t - 190) & 255], b = history_[(t - 180) & 255];
  if (std::abs(a - b) > 550 || decide_) {
    Fit f = match(t);
    if (f.error < .50 && (!decide_ || f.error < best_.error)) {
      if (!decide_)
        decide_ = t + 6;
      best_ = f;
    }
  }
  if (decide_ && t >= decide_) {
    decide_ = 0;
    next_ = best_.tick + symbolSpacing;
    collected_ = syncSymbols;
    wire_.fill(0);
  }
  return false;
}
} // namespace ysf
