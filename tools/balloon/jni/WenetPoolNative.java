package dev.carpathian.sdr;
import java.nio.*;
import java.nio.file.*;
import java.io.*;
public final class WenetPoolNative {
    static {System.loadLibrary("auto_pool_test");}
    static native int apiVersion();
    static native long attach(long pool,int profile,int rate,long center,double offset,double bandwidth,int queue);
    static native int read(long handle,byte[] bytes,long[] samples,long[] timing,long[] stats);
    static native boolean current(long handle,long epoch);
    static native boolean reached(long handle,int generation,long through);
    static native void stats(long handle,long[] values);
    static native void retire(long handle);
    static native boolean detach(long handle);
    static native void release(long handle);
    static native long testPool();
    static native void testPush(long pool,long handle,byte[] bytes,int count,long first);
    static native void testClose(long pool);
    static void check(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args)throws Exception {
        check(apiVersion()==2);long pool=testPool();long h=attach(pool,3,2000000,434000000,0,2000000,16);
        byte[] packet=new byte[1024];long[] samples=new long[4],timing=new long[14],stats=new long[10];
        boolean bounds=false;try{read(h,packet,samples,new long[6],stats);}catch(IllegalStateException e){bounds=true;}check(bounds);
        byte[] iq=Files.readAllBytes(Path.of(args[0]));ByteBuffer input=ByteBuffer.wrap(iq).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer output=ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN);long first=0,packets=0,lastEpoch=0;
        ByteArrayOutputStream decoded=new ByteArrayOutputStream();
        while(input.remaining()>=8){
            int count=Math.min(4096,input.remaining()/8);output.clear();
            for(int i=0;i<count*2;i++){float v=Math.max(-.99f,Math.min(.99f,input.getFloat()*.2f));output.putShort((short)Math.round(v*32768));}
            testPush(pool,h,output.array(),count,first);first+=count;
            int n;while((n=read(h,packet,samples,timing,stats))>=0){
                check(timing[7]==7);lastEpoch=timing[0];check(current(h,lastEpoch));
                for(int i=0;i<n;i++){check(timing[10+i]==1 && timing[6]==1 && timing[8]==2 && timing[9]==1);check(samples[i]<=timing[5]);decoded.write(packet,i*256,256);++packets;}
            }
        }
        check(java.util.Arrays.equals(decoded.toByteArray(),Files.readAllBytes(Path.of(args[1]))));
        check(packets==52 && reached(h,1,first));check(read(h,packet,samples,timing,stats)==-1);
        long[] worker=new long[9];stats(h,worker);check(worker[0]==0 && worker[6]==0);
        retire(h);check(!current(h,lastEpoch));check(detach(h));release(h);testClose(pool);
        System.out.println("PASS real pool JNI ABI2: 14 timing fields; short-buffer refusal; Auto v2 52 exact packets once; progress/EOF empty; retire/detach gates");
    }
}
