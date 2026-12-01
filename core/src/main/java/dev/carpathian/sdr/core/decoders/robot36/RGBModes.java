/*
RGB modes

Copyright 2024 Ahmet Inan <xdsopl@gmail.com>
*/

package dev.carpathian.sdr.core.decoders.robot36;

@SuppressWarnings("UnnecessaryLocalVariable")
public final class RGBModes {

	public static RGBDecoder Martin(String name, int code, double channelSeconds, int sampleRate) {
		double syncPulseSeconds = 0.004862;
		double separatorSeconds = 0.000572;
		double scanLineSeconds = syncPulseSeconds + separatorSeconds + 3 * (channelSeconds + separatorSeconds);
		double greenBeginSeconds = separatorSeconds;
		double greenEndSeconds = greenBeginSeconds + channelSeconds;
		double blueBeginSeconds = greenEndSeconds + separatorSeconds;
		double blueEndSeconds = blueBeginSeconds + channelSeconds;
		double redBeginSeconds = blueEndSeconds + separatorSeconds;
		double redEndSeconds = redBeginSeconds + channelSeconds;
		return new RGBDecoder("Martin " + name, code, 320, 256, 0, scanLineSeconds, greenBeginSeconds, redBeginSeconds, redEndSeconds, greenBeginSeconds, greenEndSeconds, blueBeginSeconds, blueEndSeconds, redEndSeconds, sampleRate);
	}

	public static RGBDecoder Scottie(String name, int code, double channelSeconds, int sampleRate) {
		double syncPulseSeconds = 0.009;
		double separatorSeconds = 0.0015;
		double firstSyncPulseSeconds = syncPulseSeconds + 2 * (separatorSeconds + channelSeconds);
		double scanLineSeconds = syncPulseSeconds + 3 * (channelSeconds + separatorSeconds);
		double blueEndSeconds = -syncPulseSeconds;
		double blueBeginSeconds = blueEndSeconds - channelSeconds;
		double greenEndSeconds = blueBeginSeconds - separatorSeconds;
		double greenBeginSeconds = greenEndSeconds - channelSeconds;
		double redBeginSeconds = separatorSeconds;
		double redEndSeconds = redBeginSeconds + channelSeconds;
		return new RGBDecoder("Scottie " + name, code, 320, 256, firstSyncPulseSeconds, scanLineSeconds, greenBeginSeconds, redBeginSeconds, redEndSeconds, greenBeginSeconds, greenEndSeconds, blueBeginSeconds, blueEndSeconds, redEndSeconds, sampleRate);
	}


    /** Wraase SC2-180: one porch followed by red, green and blue without gaps. */
    public static RGBDecoder Wraase_SC2_180(int sampleRate) {
        double sync = .0055225, porch = .0005, channel = .235;
        double r = porch, g = r + channel, b = g + channel, end = b + channel;
        return new RGBDecoder("Wraase SC2-180",55,320,256,0,
            sync+porch+3*channel,porch,r,g,g,b,b,end,end,sampleRate);
    }
}
