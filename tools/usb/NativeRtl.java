package dev.carpathian.sdr;
public class NativeRtl {
 static {System.loadLibrary("fake_rtl_usb");}
 static native long openDevice(int fd) throws java.io.IOException;
 static native String[] identity(long h);
 static native void start(long h,int rate,long hz,int gain) throws java.io.IOException;
 static native int tune(long h,long hz);
 static native int readStarts();
 static native int configurations();
 static native long lastFrequency();
 static long open(int fd,int rate,long hz,int gain)throws java.io.IOException {
  long h=openDevice(fd);try {start(h,rate,hz,gain);return h;}
  catch(Throwable e){close(h);throw e;}
 }
 static native int read(long h,byte[] data,long[] info);
 static native long[] rateCounters(long h);
 static native long[] close(long h);
 static native int liveDevices();
 static void require(boolean value){if(!value)throw new AssertionError();}
 public static void main(String[] args)throws Exception {
  int reads=readStarts(),configured=configurations();
  long probe=openDevice(20);
  require(readStarts()==reads && configurations()==configured);
  String[] found=identity(probe);
  require(found.length==5 && found[0].equals("RTLSDRBlog") && found[1].equals("Blog V4") && found[2].equals("serial-123") && found[3].equals("6") && found[4].equals("0"));
  // Closing before configuration (validation failure / cancellation) must never wait for a worker.
  close(probe);require(liveDevices()==0 && readStarts()==reads);
  probe=openDevice(21);require(identity(probe)[4].equals("-7"));close(probe);
  probe=openDevice(20);start(probe,2048000,7000000L,-1);require(lastFrequency()==7000000L);
  for(long hz:new long[]{28799999L,28800000L,28800001L,1000000L}) {
   require(tune(probe,hz)==0 && lastFrequency()==hz);require(liveDevices()==1);
  }
  close(probe);require(liveDevices()==0);

  try {open(-1,2048000,1090000000L,0);throw new AssertionError();}
  catch(java.io.IOException expected){require(expected.getMessage().contains("open/initial control") && expected.getMessage().contains("-2"));}
  String[] stages={"sample rate","frequency","gain mode","digital AGC","gain","endpoint buffer reset"};
  for(int i=0;i<stages.length;i++) {
   try {open(10+i,2048000,1090000000L,0);throw new AssertionError();}
   catch(java.io.IOException expected){require(expected.getMessage().contains(stages[i]) && expected.getMessage().contains("-7"));}
   require(liveDevices()==0);
  }
  long h=open(1,2048000,1090000000L,0);require(h!=0);
  Thread.sleep(200);byte[] bytes=new byte[32768];long[] info=new long[14];
  require(read(h,bytes,info)==32768);require(info[3]>0 && info[0]==info[3]*16384 && info[4]==8);
  require((bytes[0]&255)==(info[0]/16384)%256 && bytes[32767]==bytes[0]);
  long[] now=rateCounters(h);require(now.length==2 && now[0]>=info[9] && now[1]==0);
  long[] end=close(h);require(end.length==15 && end[14]==0 && end[1]==end[2]+end[3]+end[5] && liveDevices()==0);
  h=open(2,2048000,1090000000L,0);require(read(h,bytes,info)==-1001);close(h);
  h=open(3,2048000,1090000000L,0);require(read(h,bytes,info)==-7);require(rateCounters(h)[1]==1 && close(h)[14]==1);
  h=open(5,2048000,1090000000L,0);
  require(read(h,bytes,info)==1024 && info[0]==0);
  require(read(h,bytes,info)==32768 && info[0]==512 && info[12]==1);
  close(h);
  for(int i=0;i<20;i++){h=open(1,2048000,1090000000L,0);close(h);require(liveDevices()==0);}
  h=open(1,2048000,1090000000L,0);
  try {read(h,new byte[2],info);throw new AssertionError();}catch(IllegalArgumentException expected){}finally{close(h);}
  require(liveDevices()==0);
  System.out.println("PASS production USB JNI with fake RTL: recoverable overrun, metadata, fatal/malformed input and immediate cancellation/cleanup");
 }
}
