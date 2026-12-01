// Host-only production JNI key/profile separation. Public generated fixture keys only.
import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.nio.file.*;
import java.util.*;
public final class Arc4JniGates {
 static final NativeDmr d=NativeDmr.INSTANCE;
 static void check(byte[] iq,int algorithm,int id,boolean retire) {
  long h=d.open("test","segment",1024000,433000000,433100000,12345,1);
  byte[] key=new byte[algorithm==0x21?5:(algorithm==0x24?16:32)];for(int i=0;i<key.length;i++)key[i]=(byte)i;
  d.setKey(h,algorithm,id,key);Arrays.fill(key,(byte)0);
  short[] pcm=new short[160];long[] f=new long[23],status=new long[8];int count=0,after=0;boolean removed=false,mismatch=false;
  try {
   for(int p=0;p<iq.length;p+=32768){int n=Math.min(32768,iq.length-p);
    if(!d.process(h,Arrays.copyOfRange(iq,p,p+n),n,12345+p/2,1))throw new AssertionError("IQ");
    d.cryptoStatus(h,status);mismatch|=status[7]==6;
    while(d.read(h,1,pcm,f)){if(removed)after++;else count++;if(f[22]!=0x21 || f[14]!=1 || f[19]!=1)throw new AssertionError("metadata");}
    if(retire && !removed && count>=50){
     // Even an invalid replacement must retire queued/native cipher state.
     try{d.setKey(h,0x21,7,new byte[16]);throw new AssertionError("invalid length accepted");}catch(IllegalStateException expected){}
     removed=true;if(d.read(h,1,pcm,f))throw new AssertionError("queued old key audio");
    }
   }
   if(retire){if(!removed||after!=0)throw new AssertionError("retirement");}
   else if(count!=0 || (algorithm!=0x21 && !mismatch))throw new AssertionError("algorithm/ID gate");
  }finally{d.close(h);}
 }
 public static void main(String[] args)throws Exception{
  byte[] iq=Files.readAllBytes(Path.of(args[0]));check(iq,0x25,7,false);check(iq,0x24,7,false);check(iq,0x21,8,false);check(iq,0x21,7,true);
  System.out.println("JNI ARC4: same-ID wrong algorithm, wrong ID, invalid replacement and queued-audio retirement PASS");
 }
}
