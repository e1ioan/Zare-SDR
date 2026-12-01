// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr.core.decoders.voice;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;

// Isolate the production JNI symbols from Android/Binder and the Kotlin app.
// Compile only into a standalone host test classpath.
final class NativeDmr {
    static native int speechApiVersion();
    static native int dataApiVersion();
    static native long open(String source, String segment, int rate, long center,
        long channel, long origin, long ticket);
    static native void enableSpeechUnits(long h, boolean enabled);
    static native long speechRevision(long h);
    static native int readSpeech(long h, long ticket, long[] fields, byte[] bits);
    static native void speechStats(long h, long[] stats);
    static native void setKey(long h, int algorithm, int id, byte[] key);
    static native boolean process(long h, byte[] iq, int count, long first, long ticket);
    static native boolean read(long h, long ticket, short[] pcm, long[] fields);
    static native void finish(long h, long ticket);
    static native void close(long h);
}

public final class SpeechJniCheck {
    static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        System.loadLibrary("sdr_dmr");
        check(NativeDmr.speechApiVersion() == 1 && NativeDmr.dataApiVersion() == 5);
        boolean builtIn = args[1].equals("on");
        long origin = (1L<<32)+17, first = origin, ticket = 17;
        long h = NativeDmr.open("synthetic","host",1024000,433000000,433100000,origin,ticket);
        byte[] key = new byte[32];
        for(int n=0;n<key.length;n++) key[n]=(byte)n;
        long[] fields = new long[64*16], audioFields = new long[24], stats = new long[3];
        byte[] bits = new byte[64*11], iq = new byte[8190];
        short[] pcm = new short[160];
        HashMap<Long,Long> active = new HashMap<>();
        int units=0, audio=0, starts=0, ends=0;
        try (InputStream in=Files.newInputStream(Path.of(args[0]))) {
            NativeDmr.setKey(h,0x25,7,key);
            Arrays.fill(key,(byte)0);
            NativeDmr.enableSpeechUnits(h,true);
            long revision = NativeDmr.speechRevision(h);
            try {
                NativeDmr.readSpeech(h,ticket,new long[1],bits);
                throw new AssertionError("Accepted undersized drain");
            } catch (IllegalStateException expected) {}
            check(NativeDmr.readSpeech(h,ticket-1,fields,bits)==0);
            int count;
            do {
                count=in.readNBytes(iq,0,iq.length);
                if(count>0) {
                    check(NativeDmr.process(h,iq,count,first,ticket));
                    first+=count/2;
                } else NativeDmr.finish(h,ticket);
                int records=NativeDmr.readSpeech(h,ticket,fields,bits);
                check(records>=0 && records<=64);
                long currentRevision=NativeDmr.speechRevision(h);
                if(currentRevision!=revision) {
                    check(records>0 && fields[0]==0);
                    revision=currentRevision;
                }
                for(int i=0;i<records;i++) {
                    int p=i*16, b=i*11;
                    check(fields[p+7]==revision);
                    int kind=(int)fields[p];
                    long token=fields[p+2], ordinal=fields[p+3];
                    if(kind==0) {active.clear();continue;}
                    if(kind==1) {check(token!=0 && active.put(token,0L)==null);starts++;continue;}
                    check(active.get(token)==ordinal);
                    if(kind==3) {active.remove(token);ends++;continue;}
                    check(kind==2 && fields[p+1]==1 && fields[p+9]>=origin && fields[p+9]<first
                        && fields[p+10]>=0 && fields[p+10]<3);
                    check(fields[p+14]==1 && fields[p+15]==1 && fields[p+4]<=fields[p+5]);
                    check((bits[b+6]&0x7f)==0);
                    for(int n=b+7;n<b+11;n++)check(bits[n]==0);
                    if(fields[p+6]!=0)for(int n=b;n<b+7;n++)check(bits[n]==0);
                    active.put(token,ordinal+1);units++;
                }
                Arrays.fill(bits,(byte)0);
                while(NativeDmr.read(h,ticket,pcm,audioFields)) {
                    check(audioFields[14]==1 && audioFields[19]==1);
                    audio++;
                }
            } while(count>0);
            check(units>400 && active.isEmpty() && starts==ends);
            NativeDmr.speechStats(h,stats);
            check(stats[0]==units && stats[1]==audio && stats[2]==0);
            check(builtIn? audio==units : audio==0);
            NativeDmr.finish(h,ticket);
            check(NativeDmr.readSpeech(h,ticket,fields,bits)==0);
            NativeDmr.enableSpeechUnits(h,false);
            check(NativeDmr.speechRevision(h)>revision);
            check(NativeDmr.readSpeech(h,ticket,fields,bits)==1 && fields[0]==0);
            System.out.printf("Production JNI %s: %d speech units, %d PCM, %d sessions, EOF/retirement/ABI passed%n",
                args[1],units,audio,starts);
        } finally {
            Arrays.fill(key,(byte)0);
            Arrays.fill(bits,(byte)0);
            NativeDmr.close(h);
        }
    }
}
