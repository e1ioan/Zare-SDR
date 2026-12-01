// Test-only JNI lifecycle/clock/status regression. No Android/audio device.
import dev.carpathian.sdr.core.decoders.voice.NativeDmr;
import java.nio.file.*;
import java.util.*;
public final class CallEventsJniCheck {
 static final NativeDmr d=NativeDmr.INSTANCE;
 static List<String> run(byte[] iq,int chunk,long origin,boolean key,int rate,int algorithm) {
  long h=d.open("fixture","segment",rate,433100000,433200000,origin,7);
  d.enableCallEvents(h);
  byte[] k=new byte[algorithm==0x21?5:(algorithm==0x24?16:32)];for(int i=0;i<k.length;i++)k[i]=(byte)i;
  if(key)d.setKey(h,algorithm,7,k);Arrays.fill(k,(byte)0);
  long[] event=new long[17],crypto=new long[8],meta=new long[23];short[] pcm=new short[160];
  boolean[] active=new boolean[2];long[] last=new long[2];int starts=0,ends=0,speech=0;boolean ready=false,missing=false;
  List<String> out=new ArrayList<>();
  for(int pos=0;pos<iq.length;pos+=chunk*2){int n=Math.min(chunk*2,iq.length-pos);byte[] b=Arrays.copyOfRange(iq,pos,pos+n);
   if(!d.process(h,b,n,origin+pos/2,7))throw new AssertionError("process");
   while(d.read(h,7,pcm,meta)){if(!key||meta[19]!=1||meta[14]!=1||meta[21]<=0||meta[22]!=algorithm)throw new AssertionError("speech labels/activity");speech++;}
   d.cryptoStatus(h,crypto);missing|=crypto[7]==1;ready|=crypto[7]==4;
   while(d.readEvent(h,7,event)){if(event[13]==1 && event[16]!=algorithm)throw new AssertionError("event algorithm");out.add(Arrays.toString(event));int s=(int)event[5]-1;
    if(event[2]<origin||event[2]>=origin+(pos+n)/2||event[2]<last[s]||event[3]<0||event[3]>2||event[9]!=1)throw new AssertionError("clock/protection");last[s]=event[2];
    if(event[0]==0){if(active[s])throw new AssertionError("duplicate");active[s]=true;starts++;}
    if(event[0]==2){if(!active[s])throw new AssertionError("orphan");active[s]=false;ends++;}
   }
  }
  d.finish(h,7);
  while(d.readEvent(h,7,event)){if(event[13]==1 && event[16]!=algorithm)throw new AssertionError("event algorithm");out.add(Arrays.toString(event));int s=(int)event[5]-1;if(event[0]!=2||!active[s]||event[2]>=origin+iq.length/2)throw new AssertionError("EOF");active[s]=false;ends++;}
  d.finish(h,7);if(d.readEvent(h,7,event))throw new AssertionError("duplicate EOF");d.close(h);
  if(starts!=2||ends!=2||active[0]||active[1]||(key?(!ready||speech!=431):(!missing||speech!=0)))throw new AssertionError("counts/status "+starts+"/"+ends+"/"+speech);
  return out;
 }
 public static void main(String[] args)throws Exception{
  byte[] iq=Files.readAllBytes(Path.of(args[0]));long origin=5_000_000_001L;int rate=args.length>1?Integer.parseInt(args[1]):1024000;int algorithm=args.length>2?Integer.decode(args[2]):0x25;
  List<String>a=run(iq,16384,origin,false,rate,algorithm),b=run(iq,4096,origin,false,rate,algorithm);if(!a.equals(b))throw new AssertionError("chunk clock drift");
  List<String> c=run(iq,16384,origin,true,rate,algorithm);
  System.out.println("JNI original IQ origin >2^32, exact chunk-invariant events, protected no-key lifecycle, AES status/audio correlation and EOF: PASS ("+a.size()+" unkeyed / "+c.size()+" keyed events)");
 }
}
