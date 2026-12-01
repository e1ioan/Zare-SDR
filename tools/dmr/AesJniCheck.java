import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.io.*;
import java.nio.file.*;
/** Production bridge on host JVM. Generated/remodulated IQ, never phone acceptance. */
public class AesJniCheck {
 static int decode(Path file, int id) throws Exception {
  NativeDmr d=NativeDmr.INSTANCE;
  long h=d.open("replay","aes-fixture",1024000,433000000,433100000,100000,1);
  byte[] key=new byte[32];for(int i=0;i<32;i++)key[i]=(byte)i;
  int frames=0;long first=100000,previous=-1;short[] pcm=new short[160];long[] meta=new long[21];
  try {
   if(id>=0)d.setAesKey(h,id,key);
   java.util.Arrays.fill(key,(byte)0);
   try(InputStream in=Files.newInputStream(file)) {
    byte[] b=new byte[32768];int n;
    while((n=in.readNBytes(b,0,b.length))>0) {
     if(!d.process(h,b,n,first,1))throw new AssertionError("rejected IQ");
     while(d.read(h,1,pcm,meta)) {
      if(id!=7 || meta[14]!=1 || meta[15]!=0 || meta[19]!=1 || meta[20]!=7 || meta[4]!=2 || meta[6]!=92 || meta[7]!=4 || meta[0]<100000 || meta[0]>=first+n/2 || meta[0]<previous)throw new AssertionError("AES/provenance gate");
      previous=meta[0];frames++;
     }
     first+=n/2;
    }
   }
   long[] diag=new long[13];d.diagnostics(h,diag);
   if(diag[2]!=frames || diag[11]!=frames || diag[9]<1 || diag[7]!=0)throw new AssertionError("AES diagnostics");
   d.finish(h,1);d.finish(h,1);
  } finally { d.close(h); }
  System.out.println("JNI AES key ID="+id+" frames="+frames);return frames;
 }
 public static void main(String[] args) throws Exception {
  Path fixture=Path.of(args[0]);
  if(decode(fixture,7)<400 || decode(fixture,-1)!=0 || decode(fixture,8)!=0)throw new AssertionError("key selection");
  System.out.println("PASS production JNI keyed IQ, original coordinates, protected/decrypted flags, counters, missing/wrong ID gates");
 }
}
