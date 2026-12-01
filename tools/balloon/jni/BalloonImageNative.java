package dev.carpathian.sdr;
import java.nio.file.*;
import java.util.*;
/** Real JNI contract check, fed independently encoded SSDV fixture packets. */
public class BalloonImageNative {
  static { System.loadLibrary("balloon_image_test"); }
  static native int apiVersion();
  static native boolean acceptedInfo(long h, long[] metadata);
  static native long create(long session, int packetLength);
  static native int accept(long h, byte[] data, int offset, long session, long sample, long millis, long hz);
  static native int info(long h, int index, long[] metadata);
  static native String callsign(long h, long call, int id);
  static native byte[] snapshot(long h, long call, int id, long[] metadata);
  static native boolean releaseImage(long h, long call, int id);
  static native void expireBefore(long h, long sample);
  static native void finish(long h);
  static native void close(long h);
  public static void main(String[] args) throws Exception {
    if(apiVersion()!=2)throw new AssertionError("image ABI");
    byte[] packets=Files.readAllBytes(Path.of(args[0]));
    long probe=create(16,256);long[] expired=new long[18];
    try {
      if(accept(probe,packets,0,16,1,1000,434000000)!=0)throw new AssertionError();
      if(!acceptedInfo(probe,expired) || expired[4]!=1 || expired[17]<=0 || expired[16]>=expired[17])throw new AssertionError("accepted progress");
      long rate=2048000;
      expireBefore(probe,(299-300)*rate);
      if(info(probe,0,expired)!=1 || expired[11]!=0)throw new AssertionError("short fade split image");
      expireBefore(probe,(301-300)*rate);
      if(info(probe,0,expired)!=1 || expired[10]!=3 || expired[11]!=1)throw new AssertionError("expiry");
      try { info(probe,0,new long[0]);throw new AssertionError("short metadata"); } catch(IllegalStateException expected) {}
      if(accept(probe,packets,256,16,3,1000,434000000)!=5)throw new AssertionError("late expiry packet");
      releaseImage(probe,expired[0],(int)expired[1]);
      if(accept(probe,packets,0,16,4,1000,434000000)!=0)throw new AssertionError("expiry closed source");
    } finally { close(probe); }
    long h=create(17,256);int saved=0,complete=0,partial=0;long[] m=new long[18];
    try {
      try { accept(h,packets,-1,17,0,0,1);throw new AssertionError(); } catch(IllegalStateException expected) {}
      try { info(h,0,new long[0]); /* no images yet: no metadata access */ } catch(IllegalStateException expected) {}
      for(int offset=0;offset<packets.length;offset+=256) {
        if(accept(h,packets,offset,17,offset,1000,434000000)!=0)throw new AssertionError("admission");
        for(int index=0;info(h,index,m)!=0;) {
          long call=m[0];int id=(int)m[1];
          if(m[11]==0){index++;continue;}
          if(!"ZARE".equals(callsign(h,call,id)))throw new AssertionError("callsign");
          byte[] image=snapshot(h,call,id,m);
          if(image==null || image.length<4 || image[0]!=(byte)255 || image[1]!=(byte)216)throw new AssertionError("JPEG");
          Files.write(Path.of(args[0]).getParent().resolve("jni-image-"+saved+".jpg"),image);
          if(m[10]==2)complete++;else partial++;
          if(!releaseImage(h,call,id))throw new AssertionError("release");saved++;
        }
      }
      finish(h);finish(h);
      while(info(h,0,m)!=0) {
        byte[] image=snapshot(h,m[0],(int)m[1],m);
        if(image==null)throw new AssertionError("EOF JPEG");
        Files.write(Path.of(args[0]).getParent().resolve("jni-image-"+saved+".jpg"),image);
          if(m[10]==2)complete++;else partial++;
        releaseImage(h,m[0],(int)m[1]);saved++;
      }
      if(saved!=3 || complete!=2 || partial!=1)throw new AssertionError("counts");
      System.out.println("PASS real JNI: packet bounds, metadata, callsign, snapshots, 2 complete + 1 partial, duplicate EOF, release");
    } finally { close(h); }
  }
}
