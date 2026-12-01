// SPDX-License-Identifier: GPL-3.0-or-later
import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.io.*;
import java.nio.file.*;
/** Real JNI bridge on host JVM, generated CU8; NOT an Android/phone test. */
public class HandheldJniCheck {
 public static void main(String[] args) throws Exception {
  NativeDmr d=NativeDmr.INSTANCE;
  long handle=d.open("replay","original",1024000,433000000,433100000,700000,1);
  long first=700000;short[] pcm=new short[160];long[] m=new long[19],s=new long[18],stats=new long[9];
  try {
   for(int mode=0;mode<3;mode++) {
    int frames=0;
    try(InputStream in=Files.newInputStream(Path.of(args[mode]))) {
     byte[] b=new byte[32768];int n;
     while((n=in.readNBytes(b,0,b.length))>0) {
      if(!d.process(handle,b,n,first,1))throw new AssertionError("current input rejected");
      while(d.read(handle,1,pcm,m)) {
       if(m[0]<700000 || m[0]>=first+n/2 || m[1]<0 || m[1]>2 || m[5]!=234002 || m[6]!=92 || m[7]!=4 || m[16]!=(mode==0?1:2) || m[17]!=(mode==0?0:1) || m[18]!=mode || m[4]!=(mode==2?2:1))throw new AssertionError("clock/identity/form generation");
       frames++;
      }
      d.status(handle,s);d.diagnostics(handle,stats);
      first+=n/2;
     }
    }
    int slot=mode==2?1:0;
    if(frames<380 || s[14+slot*2]!=(mode==0?1:2) || s[15+slot*2]!=(mode==0?0:1) || stats[8]!=mode)throw new AssertionError("extended slot/diagnostics contract");
    System.out.println("PASS host JNI handheld mode="+mode+" frames="+frames+" voice input generation="+stats[8]);
   }
   d.finish(handle,1);d.finish(handle,1);
   if(d.process(handle,new byte[2],2,first,1))throw new AssertionError("EOF not terminal");
  } finally {d.close(handle);}
 }
}
