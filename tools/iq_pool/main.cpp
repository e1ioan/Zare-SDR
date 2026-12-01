#include "test_support.h"

#include <cerrno>
#include <cstring>
#include <limits>

namespace test {
void deterministic();
void wakeTiming();
void stress(uint64_t total, uint64_t seed);
}

int main(int argc, char** argv) {
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
    if (argc == 2 && std::strcmp(argv[1], "--deterministic") == 0) {
        test::deterministic();
        return 0;
    }
    if (argc == 2 && std::strcmp(argv[1], "--wake-timing") == 0) {
        test::wakeTiming();
        return 0;
    }
    CHECK(argc == 3);
    char* end = nullptr;
    errno = 0;
    const uint64_t count = std::strtoull(argv[1], &end, 0);
    CHECK(!errno && end != argv[1] && !*end && count > 0 && count < (1ULL << 40));
    errno = 0;
    const uint64_t seed = std::strtoull(argv[2], &end, 0);
    CHECK(!errno && end != argv[2] && !*end && seed && seed != 17 && seed != 31 &&
          seed != 81 && seed != 417);
    test::deterministic();
    test::stress(count, seed);
}
