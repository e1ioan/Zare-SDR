#pragma once
#include "../balloon/modem_types.h"
#include <complex>
#include <memory>
namespace sdr::balloon {
class HorusModem {
public:
    explicit HorusModem(WenetConfig config);
    ~HorusModem();
    void push(const std::complex<float>*, size_t, uint64_t);
    void gap(uint64_t);
    bool pop(WenetPacket&);
    const WenetStats& stats() const;
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
}
