// SPDX-License-Identifier: GPL-3.0-or-later
import jmbe.codec.ambe.AMBEAudioCodec;
import jmbe.codec.ambe.AMBEFrame;
import java.nio.file.*;
import java.io.*;
import java.util.*;
public class VocoderOracle {
 public static void main(String[] args)throws Exception {
  AMBEAudioCodec codec=new AMBEAudioCodec();int checked=0,unreliable=0;
  try(OutputStream out=Files.newOutputStream(Path.of(args[1]))) {
   for(String row:Files.readAllLines(Path.of(args[0]))) {
    String[] columns=row.split(",");byte[] encoded=HexFormat.of().parseHex(columns[0]);
    AMBEFrame frame=new AMBEFrame(encoded);int[] actual=frame.getB();
    int errors=Integer.parseInt(columns[10]);
    if(errors<=3 && actual!=null) {
     for(int b=0;b<9;++b)if(actual[b]!=Integer.parseInt(columns[b+1]))
      throw new Exception("parameter mismatch frame="+checked+" field="+b);
     ++checked;
    }else ++unreliable;
    for(float sample:codec.getAudio(encoded)) {
     int v=(int)Math.max(-32760,Math.min(32760,sample*32760));
     out.write(v&255);out.write((v>>8)&255);
    }
   }
  }
  if(checked<100)throw new Exception("too few verified voice frames");
  System.out.println("JMBE exact nine-parameter frame matches="+checked+" unreliable="+unreliable);
 }
}
