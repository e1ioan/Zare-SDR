package dev.carpathian.sdr.voice;

import java.util.Arrays;

class CodecNative {
    static { System.loadLibrary("zare_voice"); }
    native long open();
    native void close(long handle);
    native long[] process(long handle,long[] records,byte[] bits);
}

/** Host exercise of the exact codec-only JNI used by the bound service. */
public class CodecContractCheck {
    /** Public host bridge for protocol-specific end-to-end replay tests. */
    public static long openNative() {return codec.open();}
    public static long[] processNative(long handle,long[] fields,byte[] bits) {
        return codec.process(handle,fields,bits);
    }
    static final int IN=7, OUT=163;
    static final CodecNative codec=new CodecNative();

    static long[] row(int kind,int profile,long token,long ordinal) {
        return new long[]{kind,profile,token,ordinal,0,0,0};
    }
    static long[] concat(long[]... rows) {
        long[] out=new long[rows.length*IN];
        for(int i=0;i<rows.length;i++) System.arraycopy(rows[i],0,out,i*IN,IN);
        return out;
    }
    static long[] process(long h,long[]... rows) {
        return codec.process(h,concat(rows),new byte[rows.length*11]);
    }
    static void check(boolean condition) {
        if(!condition) throw new AssertionError();
    }
    static void rejected(Runnable block) {
        try {block.run(); throw new AssertionError("Invalid request accepted");}
        catch(IllegalArgumentException expected) {}
    }
    public static void main(String[] args) {
        long h=codec.open();
        try {
            long[] a=process(h,row(0,1,0,0),row(1,1,10,0),row(1,1,11,0),
                    row(2,1,10,0),row(2,1,11,0));
            check(a.length==5*OUT && a[3*OUT]==10 && a[4*OUT]==11);
            check(Arrays.equals(Arrays.copyOfRange(a,3*OUT+3,4*OUT),
                    Arrays.copyOfRange(a,4*OUT+3,5*OUT)));
            rejected(()->process(h,row(2,1,10,0)));
            rejected(()->process(h,row(2,1,11,1)));
            for(int profile=1;profile<=4;profile++) {
                long token=20+profile;
                long[] first=process(h,row(0,1,0,0),row(1,profile,token,0),row(2,profile,token,0));
                check(first.length==3*OUT && first[2*OUT]==token && first[2*OUT+1]==0);
                process(h,row(3,profile,token,1));
                final int p=profile;
                rejected(()->process(h,row(2,p,token,1)));
                long[] second=process(h,row(0,1,0,0),row(1,profile,token+100,0),row(2,profile,token+100,0));
                check(Arrays.equals(Arrays.copyOfRange(first,2*OUT+2,3*OUT),
                        Arrays.copyOfRange(second,2*OUT+2,3*OUT)));
            }
            process(h,row(0,1,0,0),row(1,1,99,0));
            process(h,row(3,1,10,1)); // retiring an old token must not reset the new call
            check(process(h,row(2,1,99,0))[0]==99);
            byte[] padding=new byte[11];padding[6]=1;
            rejected(()->codec.process(h,row(2,1,99,1),padding));
            rejected(()->codec.process(h,new long[65*IN],new byte[65*11]));
            System.out.println("PASS codec profiles, two independent slots, resets, sequence, end and bounded input");
        } finally {codec.close(h);}
    }
}
