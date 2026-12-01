package dev.carpathian.sdr.voice.api;

interface IVoiceCodec {
    // API 1 supports profiles 1..3. API 2 adds profile 4 (D-STAR AMBE 3600x2400).
    // The 49 recovered parameters are packed MSB first, with zero padding.
    int version();
    // Seven longs per ordered record: kind, profile, token, ordinal, first,
    // total, erasure. Eleven bytes per record. Result: token, ordinal,
    // outcome and 160 signed PCM samples per row. Lifecycle rows return -1.
    long[] process(in long[] records, in byte[] bits);
}
