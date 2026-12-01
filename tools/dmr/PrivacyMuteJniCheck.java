import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.io.*;
import java.nio.file.*;
/** Host-only regression. Input: synthetic IQ of a generated protected/pi-only/so-only fixture. */
public class PrivacyMuteJniCheck {
 public static void main(String[] args) throws Exception {
  NativeDmr d=NativeDmr.INSTANCE;
  for(boolean override:new boolean[]{false,true,false}) {
   long h=d.open("test","privacy",1024000,433000000,433100000,0,1);
   int clear=0,protectedFrames=0;long first=0;
   try(InputStream in=Files.newInputStream(Path.of(args[0]))) {
    d.setIgnorePrivacyMute(h,override);
    byte[] b=new byte[32768];short[] pcm=new short[160];long[] meta=new long[16];int n;
    while((n=in.readNBytes(b,0,b.length))>0) {
     if(!d.process(h,b,n,first,1))throw new AssertionError("input rejected");
     while(d.read(h,1,pcm,meta)) {
      if(meta[4]==1) {if(meta[14]!=0 || meta[15]!=0)throw new AssertionError("clear label");clear++;}
      else if(meta[4]==2) {
       if(!override || meta[14]!=1 || meta[15]!=1 || meta[5]!=234002 || meta[6]!=92)throw new AssertionError("protected metadata/gate");
       protectedFrames++;
      } else throw new AssertionError("slot");
     }
     first+=n/2;
    }
    d.finish(h,1);
    if(clear<200 || (override ? protectedFrames<200 : protectedFrames!=0))throw new AssertionError("counts");
    System.out.println("PASS JNI privacy override="+override+" clear="+clear+" protected="+protectedFrames);
   } finally {d.close(h);}
  }
 }
}
