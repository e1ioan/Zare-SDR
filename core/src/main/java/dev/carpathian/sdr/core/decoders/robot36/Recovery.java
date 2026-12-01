package dev.carpathian.sdr.core.decoders.robot36;

/** Worker-confined, bounded adapter. Input is scratch: upstream demodulates in place. */
public final class Recovery {
    public static final int HISTORY_ROWS = 2048;
    private final PixelBuffer scope = new PixelBuffer(640, 2 * HISTORY_ROWS);
    private final PixelBuffer frame = new PixelBuffer(640, 496);
    private final Decoder decoder = new Decoder(scope, frame, "Raw", 16000);
    public Recovery(String mode) { decoder.setMode(mode); }
    public void process(float[] pcm) { decoder.process(pcm, 0); }
    public void finish() { decoder.finishFinite(); }
    public String mode() { return decoder.currentMode.getName(); }
    public long headerTick() { return decoder.headerTick; }
    public long headers() { return decoder.headerSerial; }
    public long syncs() { return decoder.syncSerial; }
    public long lines() { return decoder.scopeSerial; }
    public int predictions() { return decoder.predictedLines; }
    public int rows() { return Math.max(0, frame.line); }
    public int width() { return frame.width; }
    public int height() { return frame.height; }
    public int[] frame() { return java.util.Arrays.copyOf(frame.pixels, frame.width * frame.height); }
    public int[] scope() { return scope(496); }
    /** Mirrored ring: return newest rows in chronological order, retaining full scan width. */
    public int[] scope(int rows) {
        if (rows < 1 || rows > HISTORY_ROWS) throw new IllegalArgumentException("Invalid scope height");
        int end = (scope.line + HISTORY_ROWS) * 640;
        return java.util.Arrays.copyOfRange(scope.pixels, end - rows * 640, end);
    }
}
