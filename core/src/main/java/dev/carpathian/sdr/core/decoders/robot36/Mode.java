/*
Mode interface

Copyright 2024 Ahmet Inan <xdsopl@gmail.com>
*/

package dev.carpathian.sdr.core.decoders.robot36;



public interface Mode {
	String getName();

	int getVISCode();

	int getWidth();

	int getHeight();

	int getFirstPixelSampleIndex();

	int getFirstSyncPulseIndex();

	int getScanLineSamples();

    /** Exclusive end of required data relative to sync end, at the fixed 16 kHz rate. */
    default int getEndSampleIndex() {
        return getScanLineSamples() - (getName().startsWith("PD ") ? 320 : 144);
    }
    default boolean finishScanLine(PixelBuffer pixels, float[] scratch, float[] samples, int width,
        int sync, int period, float offset, int available) {
        return decodeScanLine(pixels,scratch,samples,width,sync,period,offset);
    }



	void resetState();

	/**
	 * @param frequencyOffset normalized correction of frequency (expected vs actual)
	 * @return true if scanline was decoded
	 */
	boolean decodeScanLine(PixelBuffer pixelBuffer, float[] scratchBuffer, float[] scanLineBuffer, int scopeBufferWidth, int syncPulseIndex, int scanLineSamples, float frequencyOffset);
}
