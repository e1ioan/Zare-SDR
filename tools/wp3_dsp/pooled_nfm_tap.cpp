#include "consumers/vfo_consumer.h"
#include "pool/iq_pool.h"

#include <fstream>
#include <iostream>
#include <thread>

int main(int argc, char** argv) {
    using namespace sdr;
    using namespace std::chrono_literals;
    if (argc != 4) return 2;
    const auto rate = uint32_t(std::stoul(argv[1]));
    constexpr uint32_t block = 4032;
    const auto config = IqPool::Config::forDepth(rate, block, 150ms);
    IqPool pool(config);
    const auto vfo = std::make_shared<VfoConsumer>(144800000, 1,
        VfoSettings{VfoMode::Nfm, 0, 12500, false, -35}, config.slots);
    const auto attachment = pool.attach(vfo);
    if (attachment.status != IqPool::AttachStatus::Attached) return 3;
    std::ifstream input(argv[2], std::ios::binary);
    std::ofstream output(argv[3], std::ios::binary);
    if (!input || !output) return 4;

    std::array<uint8_t, block * 2> bytes;
    uint64_t offered = 0, inputFirst = 0, nextPcm = 0;
    while (input.read(reinterpret_cast<char*>(bytes.data()), bytes.size()) || input.gcount()) {
        const auto byteCount = size_t(input.gcount());
        if (byteCount % 2) return 5;
        const auto count = uint32_t(byteCount / 2);
        if (pool.pushCu8(bytes.data(), byteCount, count, {inputFirst, rate, 144800000, 1, false})
            != IqPool::Push::Published) return 6;
        ++offered;
        inputFirst += count;
        const auto deadline = std::chrono::steady_clock::now() + 5s;
        for (;;) {
            const auto stats = pool.consumerStats(attachment.handle);
            if (stats && stats->blocks == offered) break;
            if (std::chrono::steady_clock::now() >= deadline) return 7;
            std::this_thread::sleep_for(50us);
        }
        VfoPcmBlock frame;
        const auto through = inputFirst * kVfoPcmRate / rate;
        if (vfo->read(1, 1, frame) != (through != nextPcm)) return 8;
        if (through == nextPcm) continue;
        if (frame.firstPcm != nextPcm || frame.count != through - nextPcm ||
            frame.sourceAnchor != 0 || frame.sourceThrough != inputFirst || frame.boundary.gap) return 9;
        output.write(reinterpret_cast<const char*>(frame.raw.data()), frame.count * sizeof(float));
        nextPcm += frame.count;
    }
    if (input.bad() || !output || vfo->stats().poolSkippedBlocks || vfo->stats().outputDroppedPcm ||
        pool.stop(2s) != IqPool::Completion::Complete) return 10;
    std::cout << "Pooled raw NFM rate=" << rate << " input_complex=" << inputFirst
              << " pcm=" << nextPcm << " first=0 block_complex=" << block
              << " decoder_input_before_playback_squelch=yes\n";
}
