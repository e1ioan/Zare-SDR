# SSTV Robot VIS host checks

Run from the AndroidSDR root with JDK 17+ and Python/NumPy:

```sh
python3 tools/sstv/run_robot_vis_checks.py --work /tmp/zare-robot-vis
python3 tools/sstv/run_robot_vis_checks.py --work /tmp/zare-robot-vis \
  --capture /private/path/robot36.wav
```

Generated/private PCM and PNGs stay in the external work directory. The optional
capture check qualifies the investigated Robot36 case: one header, 240 rows,
completion between 36 and 38 seconds and identical Auto/manual/split pixels.
It is not a generic acceptance check for every possible multi-image SSTV WAV.
The replay converter implements the existing 49-tap PcmRateConverter coefficient,
grid and finite-tail rules for 64-to-16 kHz. Equal-rate 16 kHz is passed through.
Other source rates are rejected by this diagnostic, not relabelled.

The host test compiles the production Java frontend and checks VIS tones,
code/parity/start/stop/truncation rejection, silence and seeded noise, raw ring
wrap, stereo selection, clean Robot36/72 colors and finite EOF, fixed internal
block boundaries, headerless origin rejection, a generated in-band VIS
interferer, corrupt parity, wrong manual mode and a 12-second noise input.
The generated interferer uses the existing independently encoded Robot36 fixture
and adds a 2300 Hz interferer only over VIS. No private waveform is bundled.

This does not compile the Kotlin plugin, coordinator or Android application.
The maintainer should also run the existing tests before integration:

```sh
./gradlew :core:test --tests '*RobotSstvTest' --tests '*PdSstvTest' --tests '*ExtraSstvTest'
```

VisToneProbe retains a two-second power-of-two PCM ring. Supported original
phase-based VIS measurements remain first; the PCM-domain measurement is used
when phase cannot validate a header. Every recovered symbol must have at least
20% coherent energy and a 3:1 winner among the three VIS tone hypotheses.
Start/stop tones, all data/parity tones, even parity and a supported mode remain
mandatory. Neither missing samples nor VIS bits are fabricated.

The pending leader-break candidate prefers coherent preceding leader audio over
short pulses inside noisy VIS. For Robot36/72 only, a validated VIS locates the
actual 1200-to-1500 Hz first porch. Subsequent 9 ms syncs must match the expected
line frontier within 2.5 ms. Missing pulses use the existing timing prediction;
those frames remain partial. Headerless scope acquisition and other modes retain
their existing line-acquisition paths.
