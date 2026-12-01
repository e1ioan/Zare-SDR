// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.core.decoders.robot36;

import java.io.*;
import java.util.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;

/** Host-only regression; no Android APIs, network or external decoder required. */
public final class RobotVisHostTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
    private static float[] read(String path) throws IOException {
        byte[] bytes = java.nio.file.Files.readAllBytes(java.nio.file.Path.of(path));
        check(bytes.length % 4 == 0, "Truncated float32 input");
        float[] pcm = new float[bytes.length / 4];
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int n = 0; n < pcm.length; n++) pcm[n] = buffer.getFloat();
        return pcm;
    }
    private static final class Result {
        final Recovery decoder;
        long completed = -1;
        int predictedAtCompletion;
        Result(Recovery decoder) { this.decoder = decoder; }
    }
    private static Result feed(float[] pcm, int chunk, String mode) {
        Result result = new Result(new Recovery(mode));
        float[] block = new float[64];
        int used = 0;
        for (int first = 0; first < pcm.length; first += chunk) {
            int through = Math.min(pcm.length, first + chunk);
            for (int n = first; n < through; n++) {
                block[used++] = pcm[n];
                if (used != 64) continue;
                result.decoder.process(block);
                used = 0;
                if (result.completed < 0 && result.decoder.rows() == result.decoder.height()) {
                    result.completed = n + 1;
                    result.predictedAtCompletion = result.decoder.predictions();
                }
            }
        }
        if (used > 0) result.decoder.process(Arrays.copyOf(block, used));
        result.decoder.finish();
        int[] finalPixels = result.decoder.frame();
        result.decoder.finish();
        check(Arrays.equals(finalPixels, result.decoder.frame()), "Repeated EOF changed pixels");
        return result;
    }
    private static float[] vis(int code, boolean badParity, boolean badStart, boolean badStop, double offset) {
        float[] samples = new float[4800];
        double phase = 0;
        for (int bit = 0; bit < 10; bit++) {
            double tone;
            if (bit == 0) tone = badStart ? 1300 : 1200;
            else if (bit == 9) tone = badStop ? 1300 : 1200;
            else {
                boolean one = bit == 8 ? (Integer.bitCount(code) & 1) != 0 : (code & (1 << (bit - 1))) != 0;
                if (bit == 8 && badParity) one = !one;
                tone = one ? 1100 : 1300;
            }
            for (int n = 0; n < 480; n++) {
                phase += 2 * Math.PI * (tone + offset) / 16000;
                samples[bit * 480 + n] = (float) (.6 * Math.sin(phase));
            }
        }
        return samples;
    }
    private static VisToneProbe probe(float[] samples) {
        VisToneProbe probe = new VisToneProbe(16000);
        for (int n = 0; n < samples.length; n += 64)
            probe.append(Arrays.copyOfRange(samples, n, Math.min(n + 64, samples.length)), 0);
        return probe;
    }
    private static void probeChecks() {
        for (int code : new int[]{8, 12, 44, 60, 95, 96}) for (double offset : new double[]{-20, 0, 20})
            check(probe(vis(code, false, false, false, offset)).decode(0, offset) == code, "VIS code/offset");
        check(probe(vis(8, true, false, false, 0)).decode(0, 0) == -1, "Accepted bad parity");
        check(probe(vis(8, false, true, false, 0)).decode(0, 0) == -1, "Accepted bad start");
        check(probe(vis(8, false, false, true, 0)).decode(0, 0) == -1, "Accepted bad stop");
        check(probe(Arrays.copyOf(vis(8, false, false, false, 0), 4700)).decode(0, 0) == -1, "Accepted truncated VIS");
        check(probe(new float[4800]).decode(0, 0) == -1, "Accepted silence");
        Random random = new Random(81491);
        for (int trial = 0; trial < 100; trial++) {
            float[] noise = new float[4800];
            for (int n = 0; n < noise.length; n++) noise[n] = (float) random.nextGaussian();
            check(probe(noise).decode(0, 0) == -1, "Accepted noise VIS");
        }
        VisToneProbe late = new VisToneProbe(16000);
        late.append(new float[48000], 0);
        late.append(vis(8, false, false, false, 0), 0);
        check(late.decode(48000, 0) == 8, "VIS failed after ring wrap");
        late.append(new float[32768], 0);
        check(late.decode(48000, 0) == -1, "Overwritten PCM was reused");
        for (int select : new int[]{1, 2, 3}) {
            float[] mono = vis(8, false, false, false, 0), stereo = new float[mono.length * 2];
            for (int n = 0; n < mono.length; n++) stereo[2 * n] = stereo[2 * n + 1] = mono[n];
            VisToneProbe channels = new VisToneProbe(16000);
            channels.append(stereo, select);
            check(channels.decode(0, 0) == 8, "Stereo channel selection changed VIS");
        }
        System.out.println("PASS VIS tones: 18 code/offset cases; bad parity/start/stop/truncation/silence and 100 noise controls rejected; ring wrap and stereo selections checked");
    }
    private static void save(Recovery decoder, String path) throws IOException {
        BufferedImage image = new BufferedImage(decoder.width(), decoder.height(), BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, decoder.width(), decoder.height(), decoder.frame(), 0, decoder.width());
        ImageIO.write(image, "png", new File(path));
    }
    public static void main(String[] args) throws Exception {
        check(args.length >= 3, "control36.f32 control72.f32 expected.png [capture.f32 preview.png]");
        probeChecks();
        BufferedImage expected = ImageIO.read(new File(args[2]));
        for (int i = 0; i < 2; i++) {
            float[] samples = read(args[i]);
            Result a = feed(samples, 137, "Auto"), b = feed(samples, 2048, "Auto");
            check(a.decoder.headers() == 1 && a.decoder.rows() == 240, "Clean Robot frame incomplete");
            check(a.decoder.predictions() == 0, "Clean Robot frame used prediction");
            check(Arrays.equals(a.decoder.frame(), b.decoder.frame()), "Caller block split changed pixels");
            int[] pixels = a.decoder.frame();
            int worst = 0;
            for (int y = 10; y <= 230; y += 30) for (int x = 20; x <= 300; x += 40)
                for (int shift : new int[]{0, 8, 16})
                    worst = Math.max(worst, Math.abs(((pixels[y * 320 + x] >>> shift) & 255) -
                        ((expected.getRGB(x, y) >>> shift) & 255)));
            check(worst <= 30, "Wrong Robot colors or row order: " + worst);
            float[] body = Arrays.copyOfRange(samples, 32000, Math.min(samples.length, 192000));
            check(feed(body, 137, "Auto").decoder.headers() == 0, "Headerless input acquired a frame origin");
            System.out.println("PASS Robot" + (i == 0 ? 36 : 72) + ": 240 rows at finite EOF, RGB error=" + worst + ", exact split pixels, headerless origin rejected");
        }
        float[] original = read(args[0]);
        float[] pair = new float[original.length * 2];
        System.arraycopy(original, 0, pair, 0, original.length);
        System.arraycopy(original, 0, pair, original.length, original.length);
        Result repeated = feed(pair, 137, "Auto");
        check(repeated.decoder.headers() == 2 && repeated.decoder.rows() == 240,
            "Successive Robot headers were lost: " + repeated.decoder.headers());
        System.out.println("PASS successive Robot36 transmissions retain both validated headers");
        float[] noisyVis = Arrays.copyOf(original, 22400);
        for (int n = 0; n < noisyVis.length; n++) {
            noisyVis[n] *= .5f;
            if (n >= 9760 && n < 14560) noisyVis[n] += (float) (.32 * Math.sin(2 * Math.PI * 2300 * n / 16000));
        }
        check(feed(noisyVis, 137, "Auto").decoder.headers() == 1, "Noisy-phase VIS was missed");
        check(feed(Arrays.copyOf(original, 14400), 137, "Auto").decoder.headers() == 0, "Incomplete header accepted");
        float[] badParity = Arrays.copyOf(original, 22400);
        for (int n = 13600; n < 14080; n++) badParity[n] = (float) (.6 * Math.sin(2 * Math.PI * 1300 * n / 16000));
        check(feed(badParity, 137, "Auto").decoder.headers() == 0, "Decoder accepted corrupt parity");
        Random random = new Random(9938);
        float[] noise = new float[192000];
        for (int n = 0; n < noise.length; n++) noise[n] = (float) (.15 * random.nextGaussian());
        check(feed(noise, 137, "Auto").decoder.headers() == 0, "Decoder acquired an image from noise");
        check(feed(original, 137, "Robot 72 Color").decoder.headers() == 0, "Manual mode accepted another mode's VIS");
        System.out.println("PASS generated in-band VIS interferer recovered; incomplete/parity-corrupt headers, 12 s noise and wrong manual mode rejected");
        if (args.length == 5) {
            float[] capture = read(args[3]);
            Result a = feed(capture, 137, "Auto"), b = feed(capture, 2048, "Robot 36 Color");
            check(a.decoder.headers() == 1 && a.decoder.rows() == 240, "Capture frame incomplete");
            check(Arrays.equals(a.decoder.frame(), b.decoder.frame()), "Manual/Auto or split capture changed pixels");
            check(a.completed >= 16000 * 36L && a.completed < 16000 * 38L, "Capture lost line order");
            check(a.predictedAtCompletion > 0, "Capture damage must remain marked as timing prediction");
            save(a.decoder, args[4]);
            System.out.printf("PASS private Robot36 capture: header=%d tick=%.6f rows=240 completed=%.6f predicted=%d; exact Manual/Auto and split pixels%n",
                a.decoder.headers(), a.decoder.headerTick() / 16000., a.completed / 16000., a.predictedAtCompletion);
        }
    }
}
