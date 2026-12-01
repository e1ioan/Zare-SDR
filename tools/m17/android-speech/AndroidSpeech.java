import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.Arm64Svc;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.linux.android.dvm.VM;
import com.github.unidbg.linux.android.dvm.DvmObject;
import com.github.unidbg.linux.android.dvm.array.ByteArray;
import com.github.unidbg.linux.android.dvm.array.ShortArray;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.android.AndroidResolver;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/** Run the unmodified NDK-built ARM64 speech ELF with only Android system dependencies. */
public final class AndroidSpeech {
    public static void main(String[] args) throws Exception {
        Path lib = Path.of(args[0]);
        Path vectors = Path.of(args[1]);
        try (AndroidEmulator emu = AndroidEmulatorBuilder.for64Bit()
                .addBackendFactory(new Unicorn2Factory(true)).build()) {
            emu.getMemory().setLibraryResolver(new AndroidResolver(23));
            VM vm = emu.createDalvikVM();
            // unidbg 0.9.8 omits this JNI array-copy API. Supply its ordinary
            // short[] copy semantics so the unmodified Android JNI can run.
            vm.getJNIEnv().getPointer(0).setPointer(210L * 8, emu.getSvcMemory().registerSvc(
                    new Arm64Svc("SetShortArrayRegion") {
                        @Override public long handle(Emulator<?> emulator) {
                            RegisterContext context = emulator.getContext();
                            ShortArray array = vm.getObject(context.getIntArg(1));
                            int start = context.getIntArg(2);
                            int count = context.getIntArg(3);
                            byte[] raw = context.getPointerArg(4).getByteArray(0, 2 * count);
                            short[] values = new short[count];
                            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(values);
                            array.setData(start, values);
                            return 0;
                        }
                    }));
            vm.loadLibrary(lib.toFile(), false);
            DvmObject<?> speech = vm.resolveClass("dev/carpathian/sdr/M17Speech").newObject(null);
            if (Files.isRegularFile(vectors)) {
                checkOwnKeys(emu, vm, speech, vectors);
                return;
            }
            for (String mode : new String[] {"3200", "1600"}) {
                byte[] input = Files.readAllBytes(vectors.resolve(mode + ".bits"));
                ByteBuffer reference = ByteBuffer.wrap(Files.readAllBytes(vectors.resolve(mode + ".pcm")))
                        .order(ByteOrder.LITTLE_ENDIAN);
                boolean high = mode.equals("3200");
                int width = high ? 16 : 8;
                long state = speech.callJniMethodLong(emu, "open(Z)J", high ? 1 : 0);
                if (state == 0) throw new AssertionError("Codec initialization failed");
                double dot = 0, x2 = 0, y2 = 0;
                int exact = 0;
                for (int off = 0; off < input.length; off += width) {
                    ByteArray bits = new ByteArray(vm, Arrays.copyOfRange(input, off, off + width));
                    ShortArray pcm = new ShortArray(vm, new short[320]);
                    speech.callJniMethod(emu, "decode(J[B[S)V", state, bits, pcm);
                    for (short sample : pcm.getValue()) {
                        short expected = reference.getShort();
                        if (sample == expected) exact++;
                        dot += (double) sample * expected;
                        x2 += (double) sample * sample;
                        y2 += (double) expected * expected;
                    }
                }
                speech.callJniMethod(emu, "close(J)V", state);
                double correlation = dot / Math.sqrt(x2 * y2);
                double rmsRatio = Math.sqrt(x2 / y2);
                if (reference.hasRemaining() || !(correlation > .98 && rmsRatio > .97 && rmsRatio < 1.03))
                    throw new AssertionError(mode + " correlation=" + correlation + " rmsRatio=" + rmsRatio);
                System.out.printf("PASS Android JNI %s %s, 3840 PCM samples, corr=%.6f RMS ratio=%.6f exact=%d%n",
                        lib.getParent().getFileName(), mode, correlation, rmsRatio, exact);
            }
        }
    }
    /** TSV payloads were computed with a separately pinned transmitter and oracle. */
    private static void checkOwnKeys(AndroidEmulator emu, VM vm, DvmObject<?> speech,
                                     Path answers) throws Exception {
        DvmObject<?> crypto = vm.resolveClass("dev/carpathian/sdr/M17CryptoNative").newObject(null);
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        int count = 0;
        java.util.HexFormat hex = java.util.HexFormat.of();
        for (String line : Files.readAllLines(answers)) {
            String[] row = line.split("\t");
            int profile = Integer.parseInt(row[0]), fn = Integer.parseInt(row[3], 16);
            ByteArray key = new ByteArray(vm, hex.parseHex(row[1]));
            ByteArray lsf = new ByteArray(vm, hex.parseHex(row[2]));
            byte[] plain = hex.parseHex(row[4]);
            ByteArray recovered = new ByteArray(vm, hex.parseHex(row[5]));
            boolean ok = crypto.callJniMethodBoolean(emu, "openPayload(I[B[BI[B)Z",
                    profile, key, lsf, fn, recovered);
            if (!ok || !Arrays.equals(plain, recovered.getValue())) throw new AssertionError(line);
            digest.update(recovered.getValue());
            for (boolean high : new boolean[] {true, false}) {
                short[][] pcm = new short[2][];
                byte[][] inputs = {plain, recovered.getValue()};
                for (int i=0; i<inputs.length; i++) {
                    long h = speech.callJniMethodLong(emu, "open(Z)J", high);
                    if (h==0) throw new AssertionError("Missing built-in speech mode");
                    ShortArray out = new ShortArray(vm, new short[320]);
                    speech.callJniMethod(emu, "decode(J[B[S)V", h,
                            new ByteArray(vm, Arrays.copyOf(inputs[i], high ? 16 : 8)), out);
                    pcm[i] = out.getValue();
                    speech.callJniMethod(emu, "close(J)V", h);
                }
                if (!Arrays.equals(pcm[0],pcm[1])) throw new AssertionError("PCM mismatch");
                ByteBuffer encoded = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN);
                for(short sample : pcm[1]) encoded.putShort(sample);
                digest.update(encoded.array());
            }
            count++;
        }
        System.out.println("PASS Android ARM64 own-key JNI and built-in Codec 2, " + count +
                " vectors, plaintext/PCM SHA-256 " + hex.formatHex(digest.digest()));
    }

}
