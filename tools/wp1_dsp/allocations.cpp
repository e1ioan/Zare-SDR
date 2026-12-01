// Host-only glibc interposition, including allocations in linked runtimes.
#include <atomic>
#include <cstdlib>
#include <cstdint>
#include <cerrno>

extern "C" {
void* __libc_malloc(size_t) noexcept;
void* __libc_calloc(size_t, size_t) noexcept;
void* __libc_realloc(void*, size_t) noexcept;
void* __libc_memalign(size_t, size_t) noexcept;
}

namespace {
std::atomic<bool> active{false};
std::atomic<uint64_t> calls{0};

void observe() {
    if (active.load(std::memory_order_relaxed)) calls.fetch_add(1, std::memory_order_relaxed);
}
}

extern "C" void* malloc(size_t size) noexcept {
    observe();
    return __libc_malloc(size);
}
extern "C" void* calloc(size_t n, size_t size) noexcept {
    observe();
    return __libc_calloc(n, size);
}
extern "C" void* realloc(void* p, size_t size) noexcept {
    observe();
    return __libc_realloc(p, size);
}
extern "C" void* aligned_alloc(size_t alignment, size_t size) noexcept {
    observe();
    return __libc_memalign(alignment, size);
}
extern "C" void* memalign(size_t alignment, size_t size) noexcept {
    observe();
    return __libc_memalign(alignment, size);
}
extern "C" int posix_memalign(void** out, size_t alignment, size_t size) noexcept {
    if (alignment < sizeof(void*) || alignment % sizeof(void*) || (alignment & (alignment - 1))) return EINVAL;
    observe();
    if (auto* p = __libc_memalign(alignment, size)) {
        *out = p;
        return 0;
    }
    return ENOMEM;
}

void startAllocationProbe() {
    active.store(true);
    auto* probe = std::malloc(32);
    if (!probe) std::abort();
    std::free(probe);
    if (calls.exchange(0) != 1) std::abort();
}

uint64_t stopAllocationProbe() {
    active.store(false);
    return calls.load();
}
