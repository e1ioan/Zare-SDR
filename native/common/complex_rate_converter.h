// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <numeric>
#include <optional>
#include <stdexcept>
#include <utility>
#include <vector>

namespace sdr::rate_conversion {

// Shared branch profiles on already normalized and frequency-selected samples.
// FIR downsampling plus bounded boxcar / band-limited interpolation profiles.
// These choices preserve the baseline arithmetic conventions, not device identities.
// Bounds: 8 kHz <= output <= input <= 10 MHz, odd length 3..4097,
// <=128 reduced phases, <=262144 coefficient elements. Construction may throw.
// History is 2*length samples; coefficients are phases*length elements. Neither
// buffer grows during processing. Float and Double coefficient profiles retain
// the baseline cast-before-normalization and exact accumulation order.
// For reduced input/output=P/Q and one-based output k, Grid::Floor emits at
// floor(k*P/Q)-1, Grid::Ceil at ceil(k*P/Q)-1 relative to reset. The fractional
// processing coordinate is k*P/Q-1; subtract (length-1)/2 for the FIR centre.
// Reset starts zero history and a new local schedule, without emitting. Callers
// own epoch/origin, downstream readiness/EOF fences and all source-gap policy.
// No EOF flush exists: only observed input advances the schedule; no fabricated
// padding or delayed completion. Existing consumers retain their centre-validity
// rules and clock representation (DMR thirds, etc.), without rounding changes.
enum class Window { Blackman, Hamming };
enum class Order { OldestFirst, NewestFirst };
enum class Grid { Floor, Ceil };
enum class Sinc { Hertz, NormalizedCutoff };

struct Specification {
    uint32_t inputRate, outputRate, length;
    double cutoffHz;
    Window window = Window::Blackman;
    Order order = Order::OldestFirst;
    Grid grid = Grid::Ceil;
    Sinc sinc = Sinc::Hertz;
};

// A rational coordinate never multiplies the absolute origin. Fraction is proper.
struct Position {
    uint64_t sample;
    uint32_t numerator, denominator;
};

// Allocation-free preflight used by both control owners and plan construction.
inline constexpr uint32_t minClock = 8000, maxClock = 10000000;
inline constexpr bool feasible(uint32_t input, uint32_t output, uint32_t taps) {
    if (output < minClock || output > input || input > maxClock ||
        taps < 3 || taps > 4097 || !(taps & 1)) return false;
    const auto phases = output / std::gcd(input, output);
    return phases <= 128 && uint64_t(phases) * taps <= 262144;
}

template<class Coefficient> class Plan {
    static constexpr double pi = 3.14159265358979323846;
    Specification spec_;
    uint32_t period_, phases_;
    std::vector<Coefficient> taps_;

public:
    explicit Plan(Specification spec) : spec_(spec) {
        if (!feasible(spec.inputRate, spec.outputRate, spec.length) ||
            !std::isfinite(spec.cutoffHz) || spec.cutoffHz <= 0 ||
            spec.cutoffHz >= spec.outputRate / 2.0 ||
            (spec.window != Window::Blackman && spec.window != Window::Hamming) ||
            (spec.order != Order::OldestFirst && spec.order != Order::NewestFirst) ||
            (spec.grid != Grid::Floor && spec.grid != Grid::Ceil) ||
            (spec.sinc != Sinc::Hertz && spec.sinc != Sinc::NormalizedCutoff))
            throw std::invalid_argument("Infeasible rate-conversion specification");
        const auto divisor = std::gcd(spec.inputRate, spec.outputRate);
        period_ = spec.inputRate / divisor;
        phases_ = spec.outputRate / divisor;
        // Fractional oldest-first and newest-first taps represent opposite ages.
        if (phases_ > 1 &&
            ((spec.order == Order::OldestFirst) != (spec.grid == Grid::Ceil)))
            throw std::invalid_argument("Fractional history order does not match emission grid");
        taps_.resize(size_t(phases_) * spec.length);
        const double f = spec.cutoffHz / spec.inputRate;
        for (uint32_t phase = 0; phase < phases_; ++phase) {
            double total = 0;
            auto* taps = taps_.data() + size_t(phase) * spec.length;
            for (uint32_t k = 0; k < spec.length; ++k) {
                const double x = double(k) - (spec.length - 1) * .5 + double(phase) / phases_;
                const double sinc = spec.sinc == Sinc::Hertz
                    ? (x == 0 ? 2 * spec.cutoffHz / spec.inputRate
                              : std::sin(2 * pi * spec.cutoffHz * x / spec.inputRate) / (pi * x))
                    : (x == 0 ? 2 * f : std::sin(2 * pi * f * x) / (pi * x));
                const double angle = 2 * pi * k / (spec.length - 1);
                const double window = spec.window == Window::Blackman
                    ? .42 - .5 * std::cos(angle) + .08 * std::cos(2 * angle)
                    : .54 - .46 * std::cos(angle);
                const double value = sinc * window;
                taps[k] = Coefficient(value);
                total += taps[k];
            }
            if (!std::isfinite(total) || total <= 0)
                throw std::invalid_argument("Unrepresentable FIR normalization");
            for (uint32_t k = 0; k < spec.length; ++k) taps[k] = Coefficient(taps[k] / total);
        }
    }

    const Specification& specification() const { return spec_; }
    uint32_t period() const { return period_; }
    uint32_t phases() const { return phases_; }
    const Coefficient* coefficients(uint32_t phase) const {
        return taps_.data() + size_t(phase) * spec_.length;
    }
    size_t coefficientBytes() const { return taps_.size() * sizeof(Coefficient); }

    // Count after N observed input samples. Split products to avoid clock overflow.
    uint64_t outputsThrough(uint64_t count) const {
        if (count > uint64_t(INT64_MAX)) throw std::overflow_error("Input clock overflow");
        const uint64_t bias = spec_.grid == Grid::Floor ? phases_ - 1 : 0;
        return count / period_ * phases_ + (count % period_ * phases_ + bias) / period_;
    }

    // Exact scheduled processing tick, k is a zero-based output ordinal.
    // A compensated estimate before the reset origin is invalid, not invented IQ.
    std::optional<Position> position(uint64_t origin, uint64_t k, bool compensateDelay) const {
        if (origin > uint64_t(INT64_MAX) || k == UINT64_MAX)
            throw std::overflow_error("Output clock overflow");
        const uint64_t ordinal = k + 1;
        const uint64_t quotient = ordinal / phases_;
        if (quotient > uint64_t(INT64_MAX) / period_)
            throw std::overflow_error("Output clock overflow");
        const uint64_t remainder = ordinal % phases_ * uint64_t(period_);
        uint64_t whole = quotient * period_ + remainder / phases_;
        const uint32_t denominator = 2 * phases_;
        const uint64_t fraction = 2 * (remainder % phases_);
        const uint64_t lag = denominator +
            (compensateDelay ? uint64_t(spec_.length - 1) * phases_ : 0);
        const uint64_t subtract = (lag + denominator - 1 - fraction) / denominator;
        if (whole < subtract) return {};
        whole -= subtract;
        if (whole > uint64_t(INT64_MAX) - origin)
            throw std::overflow_error("Absolute output clock overflow");
        return Position{origin + whole, uint32_t((fraction + denominator - lag % denominator) % denominator),
                        denominator};
    }
};

namespace detail {
template<class Sample, class Coefficient>
bool push(const Plan<Coefficient>& plan_, Sample* history, uint32_t& write_,
          uint32_t& phase_, Sample value, Sample& result) noexcept {
        const auto& spec = plan_.specification();
        const uint32_t length = spec.length;
        const bool newest = spec.order == Order::NewestFirst;
        if (newest) write_ = write_ == 0 ? length - 1 : write_ - 1;
        history[write_] = history[write_ + length] = value;
        if (!newest && ++write_ == length) write_ = 0;
        phase_ += plan_.phases();
        if (phase_ < plan_.period()) return false;
        phase_ -= plan_.period();
        const uint32_t phase = spec.grid == Grid::Floor ? plan_.phases() - 1 - phase_ : phase_;
        const auto* taps = plan_.coefficients(phase);
        const auto* samples = history + write_;
        result = Sample{};
        for (uint32_t k = 0; k < length; ++k) result += samples[k] * taps[k];
        return true;
    }
} // namespace detail

template<class Sample, class Coefficient = float> class Converter {
    const Plan<Coefficient> plan_;
    std::vector<Sample> history_;
    uint32_t write_ = 0, phase_ = 0;

public:
    explicit Converter(Plan<Coefficient> plan)
        : plan_(std::move(plan)), history_(2 * plan_.specification().length) { reset(); }
    explicit Converter(Specification spec) : Converter(Plan<Coefficient>(spec)) {}
    Converter(const Converter&) = delete;
    Converter& operator=(const Converter&) = delete;

    const Plan<Coefficient>& plan() const { return plan_; }
    size_t stateBytes() const { return sizeof(*this) + history_.size() * sizeof(Sample); }

    void reset() noexcept {
        std::fill(history_.begin(), history_.end(), Sample{});
        write_ = 0;
        phase_ = plan_.specification().grid == Grid::Floor ? plan_.phases() - 1 : 0;
    }

    // At most one output per observed input. No flush/padding, allocation, locks,
    // I/O, global clock scaling or pointers retained from the caller.
    bool push(Sample value, Sample& result) noexcept {
        return detail::push(plan_, history_.data(), write_, phase_, value, result);
    }
};

// Fixed-capacity sibling for branch-owned immutable plans. The caller owns the
// plan and passes it each call; no plan/lease pointer is retained. Reset with the
// same plan before processing a new stream or changing the plan. No allocation.
template<class Sample, class Coefficient, size_t MaxLength> class FixedConverter {
    std::array<Sample, 2 * MaxLength> history_{};
    uint32_t write_ = 0, phase_ = 0;
public:
    void reset(const Plan<Coefficient>& plan) {
        if (plan.specification().length > MaxLength)
            throw std::invalid_argument("Fixed FIR capacity exceeded");
        history_.fill(Sample{}); write_ = 0;
        phase_ = plan.specification().grid == Grid::Floor ? plan.phases() - 1 : 0;
    }
    bool push(const Plan<Coefficient>& plan, Sample value, Sample& result) noexcept {
        return detail::push(plan, history_.data(), write_, phase_, value, result);
    }
};

// Normalized moving-average cascade. Each stage is normalized BEFORE the next
// stage, exactly as in the qualified channel-bank profile. Integer decimation is
// applied after all stages. FIR response is ((1-z^-D)/(D*(1-z^-1)))^Stages,
// group delay Stages*(D-1)/2 input samples; first output on input D-1.
// Rebase is caller-signaled before inserting the next
// sample, allowing its existing source-clock/NCO maintenance cadence to remain
// unchanged. Capacity, phase and history are bounded; reset/push never allocate.
template<class Sample, size_t Stages, size_t MaxFactor> class BoxcarCascade {
    static_assert(Stages > 0 && MaxFactor > 0, "Boxcar dimensions must be positive");
    std::array<std::array<Sample, MaxFactor>, Stages> history_{};
    std::array<Sample, Stages> sums_{};
    uint32_t factor_ = 1, write_ = 0, phase_ = 0;
    double inverse_ = 1;
public:
    void reset(uint32_t factor) {
        if (!factor || factor > MaxFactor)
            throw std::invalid_argument("Boxcar decimation capacity exceeded");
        factor_ = factor; inverse_ = 1.0 / factor; write_ = phase_ = 0;
        for (auto& stage : history_) stage.fill(Sample{});
        sums_.fill(Sample{});
    }
    uint32_t position() const { return write_; }
    const std::array<Sample, Stages>& sums() const { return sums_; }
    bool push(Sample value, Sample& result, bool rebase = false) noexcept {
        if (rebase) {
            sums_.fill(Sample{});
            for (size_t stage = 0; stage < Stages; ++stage)
                for (uint32_t i = 0; i < factor_; ++i) sums_[stage] += history_[stage][i];
        }
        for (size_t stage = 0; stage < Stages; ++stage) {
            sums_[stage] += value - history_[stage][write_];
            history_[stage][write_] = value;
            if (stage + 1 < Stages) value = sums_[stage] * inverse_;
        }
        if (++write_ == factor_) write_ = 0;
        if (++phase_ < factor_) return false;
        phase_ = 0; result = sums_[Stages - 1] * inverse_; return true;
    }
};

// Exact rational linear interpolation of an ALREADY band-limited stream. This
// is not an anti-alias filter. No padding/EOF flush; first previous value is zero,
// preserving the established channel-bank startup and ceil output schedule.
// Reduced P=input/gcd, Q=output/gcd: count=floor(N*Q/P), output k>=1
// interpolates processing coordinate k*P/Q-1. Phase is bounded by P; callers
// retain their existing original-IQ clock/delay compensation and EOF fences.
template<class Sample> class LinearDownsampler {
    uint32_t period_ = 1, increment_ = 1, phase_ = 0;
    Sample previous_{};
public:
    void reset(uint32_t input, uint32_t output) {
        if (!input || !output || output > input)
            throw std::invalid_argument("Invalid interpolation rates");
        auto divisor = std::gcd(input, output);
        const auto period = input / divisor, increment = output / divisor;
        if (period > 10000000) throw std::invalid_argument("Interpolation period budget exceeded");
        period_ = period; increment_ = increment;
        phase_ = 0; previous_ = Sample{};
    }
    bool push(Sample value, Sample& result) noexcept {
        const Sample prior = previous_; previous_ = value;
        phase_ += increment_;
        if (phase_ < period_) return false;
        phase_ -= period_;
        const double fraction = 1 - double(phase_) / increment_;
        result = prior + fraction * (value - prior); return true;
    }
};

inline Specification blackman(uint32_t input, uint32_t output, uint32_t length,
                               double cutoff, Grid grid = Grid::Ceil) {
    if (output == 0) throw std::invalid_argument("Zero output sample rate");
    const bool fractional = input % output != 0;
    return {input, output, length, cutoff, Window::Blackman,
            fractional && grid == Grid::Floor ? Order::NewestFirst : Order::OldestFirst,
            grid, fractional ? Sinc::NormalizedCutoff : Sinc::Hertz};
}

inline Specification hamming(uint32_t input, uint32_t output, uint32_t length, double cutoff) {
    return {input, output, length, cutoff, Window::Hamming, Order::NewestFirst,
            Grid::Floor, Sinc::NormalizedCutoff};
}

// Short, bounded integer interpolation before translation when the input clock
// is below the VFO's channel clock. All phases use the same input history.
template<class Sample> class IntegerInterpolator {
    static constexpr unsigned length = 33;
    unsigned factor_, write_ = 0;
    std::array<Sample, length * 2> history_{};
    std::array<float, length * 32> coefficients_{};
public:
    explicit IntegerInterpolator(unsigned factor) : factor_(factor) {
        if (factor < 2 || factor > 32) throw std::invalid_argument("Interpolation factor");
        constexpr double pi = 3.14159265358979323846;
        for (unsigned phase = 0; phase < factor; ++phase) {
            const double fraction = double(phase) / factor;
            double total = 0;
            for (unsigned n = 0; n < length; ++n) {
                const double x = double(n) - (length - 1) * .5 - fraction;
                const double angle = 2 * pi * n / (length - 1);
                const double window = .42 - .5 * std::cos(angle) + .08 * std::cos(2 * angle);
                const auto tap = (x == 0 ? 1.0 : std::sin(pi * x) / (pi * x)) * window;
                coefficients_[phase * length + n] = float(tap);
                total += tap;
            }
            for (unsigned n = 0; n < length; ++n) coefficients_[phase * length + n] /= float(total);
        }
    }
    void reset() { history_.fill({}); write_ = 0; }
    template<class Emit> void push(Sample value, Emit emit) {
        history_[write_] = history_[write_ + length] = value;
        if (++write_ == length) write_ = 0;
        for (unsigned phase = 0; phase < factor_; ++phase) {
            Sample result{};
            for (unsigned n = 0; n < length; ++n)
                result += history_[write_ + n] * coefficients_[phase * length + n];
            emit(result);
        }
    }
};

// The current wide coarse profile, parameterized by the actual rate.
// 48 taps per output period, rounded to an odd length; -6 dB cutoff 100 kHz.
// Qualification probes cover passband 0..90 kHz and the 128 kHz alias edge.
inline Specification coarse256(uint32_t input, Grid grid) {
    const uint64_t half = (24ULL * input + 255999) / 256000;
    if (half > 2048) throw std::invalid_argument("Coarse filter length budget exceeded");
    return blackman(input, 256000, uint32_t(2 * half + 1), 100000, grid);
}
}  // namespace sdr::rate_conversion
