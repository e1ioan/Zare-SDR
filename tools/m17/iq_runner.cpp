// Host adapter. Same normalization and modem as the live worker.
#include "../../native/common/iq_normalization.h"
#include "../../native/m17/modem.h"
#include <cstring>
#include <ctime>
#include <iomanip>
#include <iostream>
#include <vector>
int main(int argc, char **argv) {
  if (argc != 4)
    return 2;
  int rate = std::stoi(argv[1]), offset = std::stoi(argv[2]);
  const std::string format(argv[3]);
  int width = format == "cu8"    ? 2
              : format == "cs16" ? 4
              : format == "cf32" ? 8
                                 : 0;
  if (!width)
    return 2;
  m17::Modem modem(rate, offset);
  const int sizes[] = {97, 4000, 13, 1871, 811};
  uint64_t input = 0;
  std::vector<uint8_t> bytes(4000 * width);
  m17::Frame f;
  auto start = std::clock();
  for (unsigned block = 0;; ++block) {
    std::cin.read((char *)bytes.data(), sizes[block % 5] * width);
    auto n = std::cin.gcount() / width;
    if (!n)
      break;
    using namespace sdr::iq_input;
    for (int i = 0; i < n; ++i) {
      auto p = bytes.data() + width * i;
      std::complex<float> z;
      if (width == 8) {
        float re, im;
        std::memcpy(&re, p, 4);
        std::memcpy(&im, p + 4, 4);
        z = {re, im};
      } else if (width == 4) {
        z = {cs16(signedLe(p)), cs16(signedLe(p + 2))};
      } else {
        z = {cu8(p[0]), cu8(p[1])};
      }
      if (!modem.push(z, f))
        continue;
      std::cout << int(f.kind) << ' ' << f.reliable << ' ' << f.sample << ' '
                << f.fraction << ' ';
      for (auto b : f.bytes)
        std::cout << std::hex << std::setw(2) << std::setfill('0') << int(b);
      std::cout << std::dec << '\n';
    }
    input += n;
  }
  std::cerr << "input=" << input
            << " cpu_s=" << double(std::clock() - start) / CLOCKS_PER_SEC
            << "\n";
}
