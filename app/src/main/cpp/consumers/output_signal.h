#pragma once

#include <atomic>
#include <cerrno>
#include <cstdint>
#include <linux/futex.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

namespace sdr {

// Single waiter. Bit zero arms the waiter; the other bits count publications
// and control events. A producer never takes a lock or waits for the reader.
class OutputSignal {
    static_assert(std::atomic<uint32_t>::is_always_lock_free);
    alignas(4) std::atomic<uint32_t> word_{0};
public:
    uint32_t sequence() const { return word_.load(std::memory_order_acquire) & ~1u; }

    void notify() noexcept {
        if (word_.fetch_add(2, std::memory_order_release) & 1u)
            syscall(SYS_futex, &word_, FUTEX_WAKE_PRIVATE, 1, nullptr, nullptr, 0);
    }

    // 1: woken by the kernel, 0: timed out, 2: sequence changed or wait interrupted.
    int wait(uint32_t prior, int timeoutMs) noexcept {
        // Compare and arm in one operation. A publication between arming and
        // the syscall changes the futex word, causing the kernel to return EAGAIN.
        if (!word_.compare_exchange_strong(prior, prior | 1u, std::memory_order_acq_rel)) return 2;
        const timespec timeout{timeoutMs / 1000, (timeoutMs % 1000) * 1'000'000L};
        const auto result = syscall(SYS_futex, &word_, FUTEX_WAIT_PRIVATE, prior | 1u,
                                    &timeout, nullptr, 0);
        const int error = errno;
        word_.fetch_and(~1u, std::memory_order_release);
        return result == 0 ? 1 : (error == ETIMEDOUT ? 0 : 2);
    }
};

}  // namespace sdr
