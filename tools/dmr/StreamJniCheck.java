import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.io.*;
import java.nio.file.*;
/** Production JNI on Linux/JVM, remodulated IQ fixture. Not an Android/device test. */
public class StreamJniCheck {
 public static void main(String[] args) throws Exception {
  NativeDmr d = NativeDmr.INSTANCE;
  long h=d.open("replay", "original", 1024000, 433000000, 433100000, 100000, 1);
  int frames=0; long first=100000, previous=-1; short[] pcm=new short[160];long[] meta=new long[14],slots=new long[14];
  try(InputStream in=Files.newInputStream(Path.of(args[0]))) {
   byte[] b=new byte[32768];int n;
   while((n=in.readNBytes(b,0,b.length))>0) {
    if(!d.process(h,b,n,first,1)) throw new AssertionError("rejected current IQ");
    while(d.read(h,1,pcm,meta)) {
     if(meta[0]<100000 || meta[0]>=first+n/2 || meta[0]<previous || meta[1]<0 || meta[1]>2 || meta[4]!=2 || meta[5]!=2222223 || meta[6]!=19535 || meta[7]!=4)throw new AssertionError("provenance/identity");
     previous=meta[0]; frames++;
    }
    d.status(h,slots);first+=n/2;
   }
   long[] diag=new long[8];d.diagnostics(h,diag);
   if(diag[2]!=frames || diag[0]<frames || diag[6]<1 || diag[7]!=0)throw new AssertionError("diagnostics");
   d.finish(h,1);d.finish(h,1);
   if(frames!=795)throw new AssertionError("frames="+frames);
   if(d.process(h,new byte[2],2,first,0))throw new AssertionError("accepted stale ticket");
   System.out.println("PASS production streaming JNI: 795 frames, numeric identity, original source coordinates, stale ticket, terminal EOF");
  } finally {d.close(h);}
 }
}
