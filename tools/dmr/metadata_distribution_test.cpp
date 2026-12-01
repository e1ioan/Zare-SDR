// SPDX-License-Identifier: GPL-3.0-or-later
#include "dmr_engine.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>

using namespace zare;

static void check(const char* path, const std::string& expected) {
    DmrEngine engine;
    engine.enableCallEvents();
    engine.setIgnorePrivacyMute(true);
    // The vault/key path stays usable with no provider. Enable a key only
    // on the deliberately clear control so the protected control stays muted.
    const uint8_t key[]{0xe2, 0x2d};
    if(expected=="clear")engine.setKey(key,sizeof(key),MotorolaBasicPrivacy,0);
    std::ifstream input(path, std::ios::binary);
    assert(input);
    std::array<int16_t, 317> block;
    uint64_t first = 0;
    unsigned starts = 0, ends = 0, reports = 0;
    auto drain = [&] {
        assert(engine.drain().empty());
        for (const auto& call : engine.drainEvents()) {
            assert(call.source && call.target && !call.decrypted);
            assert(call.privacy == (expected == "protected"));
            if (call.kind == DmrCallKind::Start) ++starts;
            if (call.kind == DmrCallKind::End) ++ends;
        }
        for (const auto& event : engine.drainData()) {
            assert(event.source == 12345 && event.destination == 54321);
            if (expected == "sms") {
                assert(event.kind == DmrDataKind::Message && event.text == "DATA TEST 001");
                assert(event.validation == 15);
            } else {
                assert(expected == "position" && event.kind == DmrDataKind::LocationReport);
                assert((event.validation & 19) == 19);
                assert(event.text.find("4100.000,N,00800.000,W") != std::string::npos);
            }
            ++reports;
        }
    };
    while (input.read(reinterpret_cast<char*>(block.data()), sizeof(block)) || input.gcount()) {
        assert(input.gcount() % 2 == 0);
        const auto count = size_t(input.gcount()) / 2;
        engine.push(block.data(), count, first);
        first += count;
        drain();
    }
    engine.finish();
    drain();
    if (expected == "clear" || expected == "protected")
        assert(starts > 0 && starts == ends && reports == 0 && engine.stats().frames > 0);
    else
        assert(reports == 3 && starts == 0);
    assert(engine.stats().emitted == 0 && engine.stats().decrypted == 0);
    assert((engine.stats().admitted>0)==(expected=="clear"));
    std::cout << expected << ": " << starts << " calls, " << reports << " data reports, zero PCM\n";
}
int main(int argc, char** argv) {
    assert(argc == 5);
    check(argv[1], "clear");
    check(argv[2], "protected");
    check(argv[3], "sms");
    check(argv[4], "position");
}
