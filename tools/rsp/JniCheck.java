// SPDX-License-Identifier: GPL-3.0-or-later
import dev.carpathian.sdr.rsp.NativeRsp;
public class JniCheck {
    interface Op {void run() throws Exception;}
    static void rejects(Op op) throws Exception {boolean failed=false;try{op.run();}catch(java.io.IOException ex){failed=true;}if(!failed)throw new AssertionError("Expected rejection");}
    static void rsp1b() throws Exception {
        long[] m=new long[27]; byte[] b=new byte[4032*4];
        long wrong=NativeRsp.create();
        try { rejects(()->NativeRsp.open(wrong,0,1,2000000,92500000,3,50)); }
        finally { NativeRsp.close(wrong,m); }
        long h=NativeRsp.create();
        try {
            rejects(()->NativeRsp.open(h,0,2,5120000,1090000000,9,50));
            NativeRsp.openFm(h,0,2,2000000,92500000,3,50,false);
            int got=NativeRsp.read(h,b,m);
            if (got<=0 || got!=m[1]*4 || m[3]!=2000000 || m[4]!=2000000 || m[18]!=92500000)
                throw new AssertionError("Invalid B IQ metadata");
            NativeRsp.preview(h,b,got,(int)m[2],new float[101],new float[1024]);
            long end=m[0]+m[1];
            rejects(()->NativeRsp.configure(h,2000000,92500000,4,50));
            NativeRsp.configure(h,2000000,100400000,3,50);
            if(NativeRsp.read(h,b,m)<=0 || m[0]<end || (m[2]&16)==0 || m[18]!=100400000)
                throw new AssertionError("Missing B retune boundary");
            NativeRsp.cancel(h); rejects(()->NativeRsp.read(h,b,m));
        } finally { NativeRsp.close(h,m); }
        long raw=NativeRsp.create();
        try {
            NativeRsp.open(raw,0,2,2000000,50000000,9,20);
            if(NativeRsp.read(raw,b,m)<=0 || m[18]!=50000000) throw new AssertionError("Missing B diagnostic IQ");
            rejects(()->NativeRsp.configure(raw,2000000,49999999,9,20));
            NativeRsp.configure(raw,2000000,1090000000,8,59);
            if(NativeRsp.read(raw,b,m)<=0 || m[18]!=1090000000 || (m[2]&16)==0)
                throw new AssertionError("Missing B diagnostic retune boundary");
        } finally { NativeRsp.close(raw,m); }
        wideProfile(2);
        autoIfProfile(2);
        System.out.println("PASS RSP1B production JNI under USB emulator: model gate, FM tuple, CS16, preview, retune, native 5.120 MS/s, cancel/close");
    }
    public static void main(String[] args) throws Exception {
        if(args.length==1 && args[0].equals("rsp1b")) { rsp1b(); return; }
        byte[] b=new byte[4032*4];long[] m=new long[22];
        long old=NativeRsp.create();rejects(()->NativeRsp.create());
        long[] extended = new long[27];
        java.util.Arrays.fill(extended, -1L);
        rejects(()->NativeRsp.open(old,0,0,2000000,100000000,3,50));
        NativeRsp.close(old,extended);
        for (int i = 22; i < extended.length; ++i) {
            if (extended[i] != 0) throw new AssertionError("Missing final counter diagnostics");
        }
        NativeRsp.close(old,m);
        long badStats=NativeRsp.create();rejects(()->NativeRsp.close(badStats,new long[1]));
        for(int n=0;n<10;++n){long h=NativeRsp.create();NativeRsp.cancel(old);
            NativeRsp.open(h,0,1,2000000,100000000,3,50);
            rejects(()->NativeRsp.read(h,new byte[1],m));
            int got=NativeRsp.read(h,b,m);if(got<=0||got%4!=0||m[3]!=2000000||m[4]!=2000000)throw new AssertionError();
            float[] pcm=new float[101], bins=new float[1024];
            int output=NativeRsp.preview(h,b,got,(int)m[2],pcm,bins);if(output<0||output>101||m[20]+m[21]!=m[9])throw new AssertionError();
            rejects(()->NativeRsp.preview(h,b,3,0,pcm,bins));
            NativeRsp.configure(h,2000000,446193750,3,40);got=NativeRsp.read(h,b,m);
            if(got<=0||(m[2]&16)==0)throw new AssertionError("Missing tune discontinuity");
            NativeRsp.cancel(h);rejects(()->NativeRsp.read(h,b,m));NativeRsp.close(h,m);NativeRsp.close(h,m);
            rejects(()->NativeRsp.read(h,b,m));}
        long fm = NativeRsp.create();
        try {
            rejects(()->NativeRsp.openFm(fm,0,1,2000000,100000000,3,50,true));
            NativeRsp.openFm(fm,0,1,2000000,100000000,3,50,false);
            if (NativeRsp.read(fm,b,m)<=0 || m[18]!=100000000) throw new AssertionError();
            long end = m[0]+m[1];
            rejects(()->NativeRsp.configure(fm,2000000,100000000,3,49));
            NativeRsp.configure(fm,2000000,100000000,3,50);
            if (NativeRsp.read(fm,b,m)<=0 || m[0]!=end || m[2]!=0)
                throw new AssertionError("Duplicate or rejected tuple broke continuity");
            end = m[0]+m[1];
            NativeRsp.configure(fm,2000000,91500000,3,50);
            if (NativeRsp.read(fm,b,m)<=0 || m[0]<end || (m[2]&16)==0 || m[18]!=91500000)
                throw new AssertionError("FM retune missing boundary or confirmed center");
        } finally {
            NativeRsp.close(fm,m);
        }
        wideProfile(1);
        autoIfProfile(1);
        System.out.println("PASS: production JNI under USB emulator: ticket lifetime, exclusive session, typed rate/buffer validation, retune, cancel, stale and repeated close");
    }
    static void autoIfProfile(int profile) throws Exception {
        byte[] b = new byte[4032*4]; long[] m = new long[33];
        long h = NativeRsp.create();
        try {
            NativeRsp.openWithAutoIf(h,0,profile,2000000,92500000,3,50,true);
            if (NativeRsp.read(h,b,m)<=0 || m[27]!=1 || m[28]!=50 || m[29]!=50)
                throw new AssertionError("Missing Auto IF metadata");
            NativeRsp.configureWithAutoIf(h,2000000,91500000,3,40,false);
            if (NativeRsp.read(h,b,m)<=0 || m[27]!=0 || m[28]!=40 || (m[2]&16)==0)
                throw new AssertionError("Manual restore or restart metadata");
        } finally { NativeRsp.close(h,m); }
    }
    static void wideProfile(int profile) throws Exception {
        byte[] b=new byte[4032*4]; long[] m=new long[34];
        long wide = NativeRsp.create();
        try {
            rejects(()->NativeRsp.open(wide,0,profile,5120000,999,3,50));
            rejects(()->NativeRsp.open(wide,0,profile,5120000,2000000001,3,50));
            NativeRsp.open(wide,0,profile,5120000,1090000000,3,50);
            int got = NativeRsp.read(wide,b,m);
            if (got<=0 || got!=m[1]*4 || m[3]!=5120000 || m[4]!=5120000 ||
                    m[18]!=1090000000 || m[33]!=5000000)
                throw new AssertionError("Wide IQ must be native CS16 at the hardware rate");
            rejects(()->NativeRsp.preview(wide,b,4,0,new float[101],new float[1024]));
            long end = m[0]+m[1];
            rejects(()->NativeRsp.configure(wide,2000000,1090000000,5,59));
            rejects(()->NativeRsp.configure(wide,5120000,1090000000,9,59));
            NativeRsp.configure(wide,5120000,1090000000,5,59);
            if (NativeRsp.read(wide,b,m)<=0 || m[3]!=5120000 || m[0]<end || (m[2]&16)==0)
                throw new AssertionError("Wide gain change must preserve clock and emit a restart marker");
            end = m[0]+m[1];
            NativeRsp.configure(wide,5120000,438475000,5,59);
            if (NativeRsp.read(wide,b,m)<=0 || m[18]!=438475000 || m[0]<end ||
                    (m[2]&16)==0 || m[33]!=5000000)
                throw new AssertionError("Wide retune missing boundary or confirmed center");
        } finally {
            NativeRsp.close(wide,m);
        }
    }
}
