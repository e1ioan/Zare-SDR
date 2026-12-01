package dev.carpathian.sdr;

/** Exercises production JNI with host-stubbed AAudio, not a playback/device test. */
public class NativeAudio {
    static {System.loadLibrary("sdr_tap_test");}
    static native long create(int rate);
    static native boolean updateOutput(long h,boolean enabled,boolean reopen);
    static native void configure(long h,int mode,int width,float sql,boolean agc);
    static native int process(long h,byte[] iq,int count,float gain,int offset,float[] tap);
    static native long processMpx(long h,byte[] iq,int count,float gain,int offset,float[] tap,float[] mpx);
    static native long[] stats(long h);
    static native void destroy(long h);
    static native long createWp1Pcm();
    static native long queuedPcm(long h);
    static native void pushWp1Pcm(long h, float[] pcm, int count, float gain);
    static native void flushWp1Pcm(long h);
    static native void voiceMode(long h, boolean enabled, long epoch);
    public static void main(String[] args) {
        for(int rate:new int[]{1024000,2048000}) for(int mode=0;mode<5;mode++) {
            int width=mode<2?12500:mode==2?10000:2800;
            long a=create(rate),b=create(rate),c=create(rate);
            try {
                for(long h:new long[]{a,b,c}) configure(h,mode,width,-20,true);
                float[] muted=new float[2048],audible=new float[2048];
                int total=0,mpxTotal=0;double energy=0,phase=0;
                float[] mpx=new float[4096];
                for(int start=0;start<rate/4;start+=16384) {
                    int samples=Math.min(16384,rate/4-start);
                    byte[] iq=new byte[samples*2];
                    for(int i=0;i<samples;i++) {
                        double t=(start+i)/(double)rate;
                        double tone=Math.sin(2*Math.PI*1000*t),amp=mode==1?5:50;
                        if(mode<2) phase+=2*Math.PI*(mode==0?50000:2500)*tone/rate;
                        else if(mode==2) {phase=0;amp=40*(1+0.5*tone);}
                        else phase=(mode==3?1:-1)*2*Math.PI*1000*t;
                        iq[2*i]=(byte)Math.round(127.5+amp*Math.cos(phase));
                        iq[2*i+1]=(byte)Math.round(127.5+amp*Math.sin(phase));
                    }
                    int n=process(a,iq,iq.length,0,0,muted);
                    long packed=processMpx(c,iq,iq.length,1,0,audible,mpx);
                    mpxTotal+=(int)(packed>>>32);
                    if(process(b,iq,iq.length,1,0,null)!=n || (int)packed!=n)
                        throw new AssertionError("Tap affects PCM count");
                    total+=n;
                    for(int i=0;i<n;i++) {
                        if(!Float.isFinite(muted[i]) || Float.floatToIntBits(muted[i])!=Float.floatToIntBits(audible[i]))
                            throw new AssertionError("Playback gain affects tap");
                        energy+=muted[i]*muted[i];
                    }
                }
                if(mpxTotal!=(mode==0?64000:0)) throw new AssertionError("Incorrect actual MPX count "+mpxTotal);
                if(total!=16000 || energy<1) throw new AssertionError("Missing fixed-rate PCM "+total+" energy="+energy);
                if(mode==1 && stats(a)[9]!=0) throw new AssertionError("NFM fixture must close playback squelch");
                System.out.println("PASS rate="+rate+" mode="+mode+": 16000 fixed-clock frames, tap independent of playback gain, null tap count preserved; energy="+energy);
            } finally {destroy(a);destroy(b);destroy(c);}
        }
        long routed=create(1024000);
        try {
            if(updateOutput(routed,false,false)) throw new AssertionError("Output must suspend");
            byte[] iq=new byte[32768];java.util.Arrays.fill(iq,(byte)130);
            float[] tap=new float[2048];
            if(process(routed,iq,iq.length,1,0,tap)<=0 || stats(routed)[0]!=0)
                throw new AssertionError("Suspended output must retain fixed-clock decoding without playback backlog");
            if(!updateOutput(routed,true,false) || !updateOutput(routed,true,true))
                throw new AssertionError("Output must reopen through actual JNI entry point");
        } finally {destroy(routed);}
        System.out.println("PASS JNI output suspension/reopen; fixed-clock processing survives missing output");
        long wp1 = createWp1Pcm();
        try {
            float[] pcm = new float[1024];
            pushWp1Pcm(wp1, pcm, pcm.length, 1f);
            if (queuedPcm(wp1) != 0 || !updateOutput(wp1, true, true))
                throw new AssertionError("WP1 output ownership");
            pushWp1Pcm(wp1, pcm, pcm.length, 1f);
            if (queuedPcm(wp1) != pcm.length)
                throw new AssertionError("WP1 PCM must enter the playback ring");
            voiceMode(wp1, true, 1);
            long speechQueue = queuedPcm(wp1);
            pushWp1Pcm(wp1, pcm, pcm.length, 1f);
            if (queuedPcm(wp1) != speechQueue)
                throw new AssertionError("Analog PCM must be suppressed during voice");
            voiceMode(wp1, false, 2);
            flushWp1Pcm(wp1);
            updateOutput(wp1, false, false);
            pushWp1Pcm(wp1, pcm, pcm.length, 1f);
            if (queuedPcm(wp1) != 0)
                throw new AssertionError("WP1 playback must stay empty while suspended");
            System.out.println("PASS WP1 PCM playback JNI, voice exclusion and focus suspension");
        } finally { destroy(wp1); }
        System.out.println("PASS real JNI PCM tap; NFM has nonzero recorded PCM with closed playback squelch. Host AAudio is a stub.");
    }
}
