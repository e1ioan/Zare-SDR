package dev.carpathian.sdr;
// Test-only stand-in for Kotlin object's native method; never part of APK.
public final class NativeSpectrum {
    public native double compute(byte[] iq, float[] bins);
    public static void main(String[] args) {
        System.load(args[0]);
        NativeSpectrum fft=new NativeSpectrum();
        for(int samples: new int[]{2048,2049,3000,4096,16384,32768}) {
            byte[] iq=new byte[2*samples]; java.util.Arrays.fill(iq,(byte)128);
            float[] bins=new float[2048];double k=fft.compute(iq,bins);
            if(k<1 || k>31)throw new AssertionError("effective averages");
            for(float bin:bins)if(!Float.isFinite(bin) || bin>-139.9f)throw new AssertionError("DC");
        }
        for(int bytes: new int[]{0,4094,4097,65538}) {
            float[] bins=new float[2048]; java.util.Arrays.fill(bins,42f);
            try {fft.compute(new byte[bytes],bins);throw new AssertionError("accepted malformed input");}
            catch(IllegalArgumentException expected) {}
            for(float bin:bins)if(bin!=42f)throw new AssertionError("changed rejected output");
        }
        try {fft.compute(new byte[4096],new float[2047]);throw new AssertionError("output size");}
        catch(IllegalArgumentException expected) {}
        try {fft.compute(null,new float[2048]);throw new AssertionError("null input");}
        catch(IllegalArgumentException expected) {}
        try {fft.compute(new byte[4096],null);throw new AssertionError("null output");}
        catch(IllegalArgumentException expected) {}
        System.out.println("PASS production spectrum JNI: variable blocks, finite DC output, bounds/null/odd validation and atomic rejected output");
    }
}
