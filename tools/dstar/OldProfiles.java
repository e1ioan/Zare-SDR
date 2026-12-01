package dev.carpathian.sdr.voice;

import java.util.Arrays;
import java.util.Random;
import java.security.MessageDigest;

/** Uses only the original API 1 envelope and profile numbers in both processes. */
public class OldProfiles {
    public static void main(String[] args) throws Exception {
        CodecNative codec = new CodecNative();
        long handle = codec.open();
        Random random = new Random(243);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try {
            for (int profile=1; profile<=3; profile++) {
                long token=profile;
                codec.process(handle,new long[]{1,profile,token,0,0,0,0},new byte[11]);
                for (int ordinal=0; ordinal<64; ordinal++) {
                    byte[] bits=new byte[11];
                    random.nextBytes(bits);
                    if(profile<3) {bits[6]&=0x80; Arrays.fill(bits,7,11,(byte)0);}
                    long[] result=codec.process(handle,new long[]{2,profile,token,ordinal,ordinal%5>3?1:0,ordinal%5,0},bits);
                    if(result.length!=163 || result[0]!=token || result[1]!=ordinal)throw new AssertionError();
                    for(int i=2;i<163;i++) {
                        digest.update((byte)result[i]);
                        digest.update((byte)(result[i]>>>8));
                    }
                }
                codec.process(handle,new long[]{3,profile,token,64,0,0,0},new byte[11]);
            }
            System.out.print(java.util.HexFormat.of().formatHex(digest.digest()));
        } finally {codec.close(handle);}
    }
}
