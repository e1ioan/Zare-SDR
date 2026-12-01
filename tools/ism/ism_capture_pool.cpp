// SPDX-License-Identifier: GPL-3.0-or-later
// Host-only loss-free replay through the real normalization, IQ pool and ISM consumer.
#include "consumers/ism_pool_consumer.h"
#include "pool/iq_pool.h"
#include "pool/iq_convert.h"
#include <chrono>
#include <fstream>
#include <iostream>
#include <thread>

int main(int argc, char** argv) {
    using namespace sdr;
    using namespace std::chrono_literals;
    if (argc < 6 || argc > 8) return 2; // input, rate, encoding, output, block complex count, optional center, bandwidth
    const auto rate = uint32_t(std::stoul(argv[2]));
    const std::string format = argv[3];
    if (format != "cu8" && format != "cs16") return 3;
    const uint32_t stride = format == "cu8" ? 2 : 4;
    const auto chunk = uint32_t(std::stoul(argv[5]));
    if (!chunk || chunk > kMaxIqComplex) return 4;
    std::ifstream input(argv[1], std::ios::binary);
    std::ofstream output(argv[4], std::ios::binary);
    if (!input || !output) return 5;
    const int64_t center = argc >= 7 ? std::stoll(argv[6]) : 433920000;
    const int bandwidth = argc >= 8 ? std::stoi(argv[7]) : int(rate);
    IqPool pool{{32, kMaxIqComplex, 1, 29}};
    auto consumer = std::make_shared<IsmPoolConsumer>(rate, center, 32, bandwidth);
    auto attached = pool.attach(consumer);
    if (attached.status != IqPool::AttachStatus::Attached) return 6;
    std::array<uint8_t, 4 * kMaxIqComplex> bytes{};
    uint64_t first = 0, blocks = 0, pulses = 0;
    while (input.read(reinterpret_cast<char*>(bytes.data()), chunk * stride) || input.gcount()) {
        const auto size = uint32_t(input.gcount());
        if (size % stride) return 7;
        const uint32_t count = size / stride;
        const InputMeta meta{first, rate, center, 1, false};
        const auto status = stride == 2 ? pool.pushCu8(bytes.data(), size, count, meta)
                                        : pool.pushCs16(bytes.data(), size, count, meta);
        if (status != IqPool::Push::Published) return 8;
        ++blocks;
        const auto deadline = std::chrono::steady_clock::now() + 5s;
        while (true) {
            const auto progress = consumer->progress();
            if (progress && progress->through == first + count) break;
            if (std::chrono::steady_clock::now() >= deadline) return 9;
            std::this_thread::yield();
        }
        IsmPoolBatch batch;
        if (!consumer->read(batch) || batch.input.first != first || batch.input.count != count ||
            !consumer->current(batch.epoch)) return 10;
        auto& b = batch.pulses;
        output.write(reinterpret_cast<char*>(&first), 8);
        output.write(reinterpret_cast<const char*>(&count), 4);
        output.write(reinterpret_cast<char*>(&b.count), 4);
        for (int n = 0; n < b.count; ++n) {
            output.write(reinterpret_cast<char*>(&b.types[n]), 4);
            output.write(reinterpret_cast<char*>(&b.highs[n]), 8);
            output.write(reinterpret_cast<char*>(&b.gaps[n]), 8);
            output.write(reinterpret_cast<char*>(&b.offsetsComplex[n]), 4);
        }
        const auto& f = batch.fsk;
        const int32_t fm[]{f.channels,f.count,f.firstOffset,f.stride};
        output.write(reinterpret_cast<const char*>(fm),sizeof(fm));
        output.write(reinterpret_cast<const char*>(f.centers.data()),sizeof(int64_t)*f.centers.size());
        for(int c=0;c<f.channels;++c)
            output.write(reinterpret_cast<const char*>(f.values[c].data()),f.count*sizeof(int16_t));
        first += count;
        pulses += b.count;
    }
    const auto stats = consumer->stats();
    if (stats.batches != blocks || stats.overflowBlocks || stats.staleBlocks || stats.rejectedBlocks ||
        stats.poolSkippedBlocks || stats.knownMissingComplex) return 11;
    consumer->retire();
    if (pool.detach(attached.handle, 5s) != IqPool::Completion::Complete) return 12;
    std::cerr << "complex=" << first << " blocks=" << blocks << " pulses=" << pulses
              << " overflow=0 stale=0 rejected=0 skipped=0\n";
    return output ? 0 : 13;
}
