/*
SSTV Decoder

Copyright 2024 Ahmet Inan <xdsopl@gmail.com>
*/

package dev.carpathian.sdr.core.decoders.robot36;

import java.util.ArrayList;
import java.util.Arrays;

public class Decoder {

	private final SimpleMovingAverage pulseFilter;
	private final Demodulator demodulator;
    private final VisToneProbe visProbe;
	private final int sampleRate;
    private final int demodulatorDelay;
	private final PixelBuffer pixelBuffer;
	private final PixelBuffer scopeBuffer;
	private final PixelBuffer imageBuffer;
	private final float[] scanLineBuffer;
	private final float[] scratchBuffer;
	private final int[] last5msSyncPulses;
	private final int[] last9msSyncPulses;
	private final int[] last20msSyncPulses;
	private final int[] last5msScanLines;
	private final int[] last9msScanLines;
	private final int[] last20msScanLines;
	private final float[] last5msFrequencyOffsets;
	private final float[] last9msFrequencyOffsets;
	private final float[] last20msFrequencyOffsets;
	private final float[] visCodeBitFrequencies;
	private final int pulseFilterDelay;
	private final int scanLineMinSamples;
	private final int syncPulseToleranceSamples;
	private final int scanLineToleranceSamples;
	private final int leaderToneSamples;
	private final int leaderToneToleranceSamples;
	private final int transitionSamples;
	private final int visCodeBitSamples;
	private final int visCodeSamples;
	private final Mode rawMode;

	private final ArrayList<Mode> syncPulse5msModes;
	private final ArrayList<Mode> syncPulse9msModes;
	private final ArrayList<Mode> syncPulse20msModes;

	protected Mode currentMode;
	public long headerSerial, syncSerial, scopeSerial, headerTick;
    private long shifted;
	public int predictedLines;
	private boolean lockMode;
	private int currentSample;
	private int leaderBreakIndex;
	private int lastSyncPulseIndex;
	private int currentScanLineSamples;
	private float lastFrequencyOffset;
	private boolean inputEnded;
    // Recovery only: tolerate erased syncs instead of requiring four consecutive intervals.
    private final long[] pdPulses = new long[8];
    private int pdPulseCount, pdPulseWrite;
    private boolean pdAnchored;
    // A validated Robot VIS establishes line zero even if individual syncs are erased.
    private boolean robotAnchored;
    private final long[] rgb5Pulses = new long[8], rgb9Pulses = new long[8];
    private int rgb5Count, rgb9Count, rgb5Write, rgb9Write;
    private boolean rgbAnchored;


	Decoder(PixelBuffer scopeBuffer, PixelBuffer imageBuffer, String rawName, int sampleRate) {
		this.sampleRate = sampleRate;
        demodulatorDelay = ((int) Math.round(.002 * sampleRate) | 1) / 2;
		this.scopeBuffer = scopeBuffer;
		this.imageBuffer = imageBuffer;
		imageBuffer.line = -1;
		pixelBuffer = new PixelBuffer(800, 2);
		demodulator = new Demodulator(sampleRate);
        visProbe = new VisToneProbe(sampleRate);
		double pulseFilterSeconds = 0.0025;
		int pulseFilterSamples = (int) Math.round(pulseFilterSeconds * sampleRate) | 1;
		pulseFilterDelay = (pulseFilterSamples - 1) / 2;
		pulseFilter = new SimpleMovingAverage(pulseFilterSamples);
		double scanLineMaxSeconds = 7;
		int scanLineMaxSamples = (int) Math.round(scanLineMaxSeconds * sampleRate);
		scanLineBuffer = new float[scanLineMaxSamples];
		double scratchBufferSeconds = 1.1;
		int scratchBufferSamples = (int) Math.round(scratchBufferSeconds * sampleRate);
		scratchBuffer = new float[scratchBufferSamples];
		double leaderToneSeconds = 0.3;
		leaderToneSamples = (int) Math.round(leaderToneSeconds * sampleRate);
		double leaderToneToleranceSeconds = leaderToneSeconds * 0.2;
		leaderToneToleranceSamples = (int) Math.round(leaderToneToleranceSeconds * sampleRate);
		double transitionSeconds = 0.0005;
		transitionSamples = (int) Math.round(transitionSeconds * sampleRate);
		double visCodeBitSeconds = 0.03;
		visCodeBitSamples = (int) Math.round(visCodeBitSeconds * sampleRate);
		double visCodeSeconds = 0.3;
		visCodeSamples = (int) Math.round(visCodeSeconds * sampleRate);
		visCodeBitFrequencies = new float[10];
		int scanLineCount = 4;
		last5msScanLines = new int[scanLineCount];
		last9msScanLines = new int[scanLineCount];
		last20msScanLines = new int[scanLineCount];
		int syncPulseCount = scanLineCount + 1;
		last5msSyncPulses = new int[syncPulseCount];
		last9msSyncPulses = new int[syncPulseCount];
		last20msSyncPulses = new int[syncPulseCount];
		last5msFrequencyOffsets = new float[syncPulseCount];
		last9msFrequencyOffsets = new float[syncPulseCount];
		last20msFrequencyOffsets = new float[syncPulseCount];
		double scanLineMinSeconds = 0.05;
		scanLineMinSamples = (int) Math.round(scanLineMinSeconds * sampleRate);
		double syncPulseToleranceSeconds = 0.03;
		syncPulseToleranceSamples = (int) Math.round(syncPulseToleranceSeconds * sampleRate);
		double scanLineToleranceSeconds = 0.001;
		scanLineToleranceSamples = (int) Math.round(scanLineToleranceSeconds * sampleRate);
		rawMode = new RawDecoder(rawName, sampleRate);

		Mode[][] groups = airModes(sampleRate);
        syncPulse5msModes = new ArrayList<>(java.util.Arrays.asList(groups[0]));
        syncPulse9msModes = new ArrayList<>(java.util.Arrays.asList(groups[1]));
        syncPulse20msModes = new ArrayList<>(java.util.Arrays.asList(groups[2]));
        currentMode = groups[1][0];
        currentScanLineSamples = currentMode.getScanLineSamples();
    }

    static Mode[][] airModes(int sampleRate) {
        return new Mode[][] {
            {
                RGBModes.Martin("1", 44, .146432, sampleRate),
                RGBModes.Martin("2", 40, .073216, sampleRate),
                RGBModes.Wraase_SC2_180(sampleRate)
            },
            {
                new Robot_36_Color(sampleRate), new Robot_72_Color(sampleRate),
                RGBModes.Scottie("1", 60, .138240, sampleRate),
                RGBModes.Scottie("2", 56, .088064, sampleRate),
                RGBModes.Scottie("DX", 76, .345600, sampleRate)
            },
            {
                new PaulDon("50", 93, 320, 256, .09152, sampleRate),
                new PaulDon("90", 99, 320, 256, .17024, sampleRate),
                new PaulDon("120", 95, 640, 496, .1216, sampleRate),
                new PaulDon("180", 96, 640, 496, .18304, sampleRate)
            }
        };
    }

    private double scanLineMean(int[] lines) {
		double mean = 0;
		for (int diff : lines)
			mean += diff;
		mean /= lines.length;
		return mean;
	}

	private double scanLineStdDev(int[] lines, double mean) {
		double stdDev = 0;
		for (int diff : lines)
			stdDev += (diff - mean) * (diff - mean);
		stdDev = Math.sqrt(stdDev / lines.length);
		return stdDev;
	}

	private double frequencyOffsetMean(float[] offsets) {
		double mean = 0;
		for (float diff : offsets)
			mean += diff;
		mean /= offsets.length;
		return mean;
	}

	private Mode detectMode(ArrayList<Mode> modes, int line) {
		Mode bestMode = rawMode;
		int bestDist = Integer.MAX_VALUE;
		for (Mode mode : modes) {
			int dist = Math.abs(line - mode.getScanLineSamples());
			if (dist <= scanLineToleranceSamples && dist < bestDist) {
				bestDist = dist;
				bestMode = mode;
			}
		}
		return bestMode;
	}

	private Mode findMode(ArrayList<Mode> modes, int code) {
		for (Mode mode : modes)
			if (mode.getVISCode() == code)
				return mode;
		return null;
	}

	private Mode findMode(ArrayList<Mode> modes, String name) {
		for (Mode mode : modes)
			if (mode.getName().equals(name))
				return mode;
		return null;
	}

	private void copyUnscaled() {
		int width = Math.min(scopeBuffer.width, pixelBuffer.width);
		for (int row = 0; row < pixelBuffer.height; ++row) {
			int line = scopeBuffer.width * scopeBuffer.line;
			System.arraycopy(pixelBuffer.pixels, row * pixelBuffer.width, scopeBuffer.pixels, line, width);
			Arrays.fill(scopeBuffer.pixels, line + width, line + scopeBuffer.width, 0);
			System.arraycopy(scopeBuffer.pixels, line, scopeBuffer.pixels, scopeBuffer.width * (scopeBuffer.line + scopeBuffer.height / 2), scopeBuffer.width);
			scopeBuffer.line = (scopeBuffer.line + 1) % (scopeBuffer.height / 2);
		}
	}

	private void copyScaled(int scale) {
		for (int row = 0; row < pixelBuffer.height; ++row) {
			int line = scopeBuffer.width * scopeBuffer.line;
			for (int col = 0; col < pixelBuffer.width; ++col)
				for (int i = 0; i < scale; ++i)
					scopeBuffer.pixels[line + col * scale + i] = pixelBuffer.pixels[pixelBuffer.width * row + col];
			Arrays.fill(scopeBuffer.pixels, line + pixelBuffer.width * scale, line + scopeBuffer.width, 0);
			System.arraycopy(scopeBuffer.pixels, line, scopeBuffer.pixels, scopeBuffer.width * (scopeBuffer.line + scopeBuffer.height / 2), scopeBuffer.width);
			scopeBuffer.line = (scopeBuffer.line + 1) % (scopeBuffer.height / 2);
			for (int i = 1; i < scale; ++i) {
				System.arraycopy(scopeBuffer.pixels, line, scopeBuffer.pixels, scopeBuffer.width * scopeBuffer.line, scopeBuffer.width);
				System.arraycopy(scopeBuffer.pixels, line, scopeBuffer.pixels, scopeBuffer.width * (scopeBuffer.line + scopeBuffer.height / 2), scopeBuffer.width);
				scopeBuffer.line = (scopeBuffer.line + 1) % (scopeBuffer.height / 2);
			}
		}
	}

	private void copyLines(boolean okay) {
		if (!okay)
			return;
		scopeSerial++;
		boolean finish = false;
		if (imageBuffer.line >= 0 && imageBuffer.line < imageBuffer.height && imageBuffer.width == pixelBuffer.width) {
			int width = imageBuffer.width;
			for (int row = 0; row < pixelBuffer.height && imageBuffer.line < imageBuffer.height; ++row, ++imageBuffer.line)
				System.arraycopy(pixelBuffer.pixels, row * width, imageBuffer.pixels, imageBuffer.line * width, width);
			finish = imageBuffer.line == imageBuffer.height;
		}
		int scale = scopeBuffer.width / pixelBuffer.width;
		if (scale <= 1)
			copyUnscaled();
		else
			copyScaled(scale);
		if (finish)
			drawLines(0xff000000, 10);
	}

	private void drawLines(int color, int count) {
		for (int i = 0; i < count; ++i) {
			Arrays.fill(scopeBuffer.pixels, scopeBuffer.line * scopeBuffer.width, (scopeBuffer.line + 1) * scopeBuffer.width, color);
			Arrays.fill(scopeBuffer.pixels, (scopeBuffer.line + scopeBuffer.height / 2) * scopeBuffer.width, (scopeBuffer.line + 1 + scopeBuffer.height / 2) * scopeBuffer.width, color);
			scopeBuffer.line = (scopeBuffer.line + 1) % (scopeBuffer.height / 2);
		}
	}

	private void adjustSyncPulses(int[] pulses, int shift) {
		for (int i = 0; i < pulses.length; ++i)
			pulses[i] -= shift;
	}

	private void shiftSamples(int shift) {
        // A new leader can arrive while the previous frame's line grid is still
        // coasting. Retain the prefix needed to validate that pending header.
        if (leaderBreakIndex > 0 &&
            visProbe.leaderScore(shifted + leaderBreakIndex - demodulatorDelay) >= .35)
            shift = Math.min(shift, Math.max(0,
                leaderBreakIndex - visCodeBitSamples - leaderToneToleranceSamples));
		if (shift <= 0 || shift > currentSample)
			return;
		shifted += shift;
		currentSample -= shift;
		leaderBreakIndex -= shift;
		lastSyncPulseIndex -= shift;
		adjustSyncPulses(last5msSyncPulses, shift);
		adjustSyncPulses(last9msSyncPulses, shift);
		adjustSyncPulses(last20msSyncPulses, shift);
		System.arraycopy(scanLineBuffer, shift, scanLineBuffer, 0, currentSample);
	}

	private boolean handleHeader() {
		if (leaderBreakIndex < visCodeBitSamples + leaderToneToleranceSamples || currentSample < leaderBreakIndex + leaderToneSamples + leaderToneToleranceSamples + visCodeSamples + visCodeBitSamples)
			return false;
		int breakPulseIndex = leaderBreakIndex;
		leaderBreakIndex = 0;
		float preBreakFreq = 0;
		for (int i = 0; i < leaderToneToleranceSamples; ++i)
			preBreakFreq += scanLineBuffer[breakPulseIndex - visCodeBitSamples - leaderToneToleranceSamples + i];
		float leaderToneFrequency = 1900;
		float centerFrequency = 1900;
		float toleranceFrequency = 50;
		float halfBandWidth = 400;
		preBreakFreq = preBreakFreq * halfBandWidth / leaderToneToleranceSamples + centerFrequency;
		if (Math.abs(preBreakFreq - leaderToneFrequency) > toleranceFrequency)
			return false;
		float leaderFreq = 0;
		for (int i = transitionSamples; i < leaderToneSamples - leaderToneToleranceSamples; ++i)
			leaderFreq += scanLineBuffer[breakPulseIndex + i];
		float leaderFreqOffset = leaderFreq / (leaderToneSamples - transitionSamples - leaderToneToleranceSamples);
		leaderFreq = leaderFreqOffset * halfBandWidth + centerFrequency;
		if (Math.abs(leaderFreq - leaderToneFrequency) > toleranceFrequency)
			return false;
		float stopBitFrequency = 1200;
		float pulseThresholdFrequency = (stopBitFrequency + leaderToneFrequency) / 2;
		float pulseThresholdValue = (pulseThresholdFrequency - centerFrequency) / halfBandWidth;
		int visBeginIndex = breakPulseIndex + leaderToneSamples - leaderToneToleranceSamples;
		int visEndIndex = breakPulseIndex + leaderToneSamples + leaderToneToleranceSamples + visCodeBitSamples;
		for (int i = 0; i < pulseFilter.length; ++i)
			pulseFilter.avg(scanLineBuffer[visBeginIndex++] - leaderFreqOffset);
		while (++visBeginIndex < visEndIndex)
			if (pulseFilter.avg(scanLineBuffer[visBeginIndex] - leaderFreqOffset) < pulseThresholdValue)
				break;
        boolean phaseStart = visBeginIndex < visEndIndex;
        visBeginIndex = phaseStart ? visBeginIndex - pulseFilterDelay : breakPulseIndex + leaderToneSamples;
		visEndIndex = visBeginIndex + visCodeSamples;
		Arrays.fill(visCodeBitFrequencies, 0);
		for (int j = 0; j < 10; ++j)
			for (int i = transitionSamples; i < visCodeBitSamples - transitionSamples; ++i)
				visCodeBitFrequencies[j] += scanLineBuffer[visBeginIndex + visCodeBitSamples * j + i] - leaderFreqOffset;
		for (int i = 0; i < 10; ++i)
			visCodeBitFrequencies[i] = visCodeBitFrequencies[i] * halfBandWidth / (visCodeBitSamples - 2 * transitionSamples) + centerFrequency;
        boolean valid = phaseStart &&
            Math.abs(visCodeBitFrequencies[0] - 1200) <= toleranceFrequency &&
            Math.abs(visCodeBitFrequencies[9] - 1200) <= toleranceFrequency;
        int visCode = 0;
        for (int i = 0; i < 8; i++) {
            float frequency = visCodeBitFrequencies[i + 1];
            valid &= Math.abs(frequency - 1100) <= toleranceFrequency ||
                Math.abs(frequency - 1300) <= toleranceFrequency;
            if (frequency < 1200) visCode |= 1 << i;
        }
        valid &= (Integer.bitCount(visCode) & 1) == 0;
        if (!valid) {
            // A second measurement of the actual PCM, with the same start/stop and parity
            // requirements. Ambiguous tones are rejected rather than inferred or repaired.
            visCode = visProbe.search(
                shifted + breakPulseIndex + leaderToneSamples - leaderToneToleranceSamples - demodulatorDelay,
                shifted + breakPulseIndex + leaderToneSamples + leaderToneToleranceSamples - demodulatorDelay,
                leaderFreqOffset * 400);
            if (visCode >= 0) {
                visBeginIndex = (int) (visProbe.visBeginTick + demodulatorDelay - shifted);
                visEndIndex = visBeginIndex + visCodeSamples;
            }
        }
        if (visCode < 0) return false;
        visCode &= 127;
		float syncPorchFrequency = 1500;
		float syncPulseFrequency = 1200;
		float syncThresholdFrequency = (syncPulseFrequency + syncPorchFrequency) / 2;
		float syncThresholdValue = (syncThresholdFrequency - centerFrequency) / halfBandWidth;
		int syncPulseIndex = visEndIndex - visCodeBitSamples;
		int syncPulseMaxIndex = visEndIndex + visCodeBitSamples;
		for (int i = 0; i < pulseFilter.length; ++i)
			pulseFilter.avg(scanLineBuffer[syncPulseIndex++] - leaderFreqOffset);
		while (++syncPulseIndex < syncPulseMaxIndex)
			if (pulseFilter.avg(scanLineBuffer[syncPulseIndex] - leaderFreqOffset) > syncThresholdValue)
				break;
		if (syncPulseIndex >= syncPulseMaxIndex)
			return false;
		syncPulseIndex -= pulseFilterDelay;
		Mode mode;
		int[] pulses;
		int[] lines;
		if ((mode = findMode(syncPulse5msModes, visCode)) != null) {
			pulses = last5msSyncPulses;
			lines = last5msScanLines;
		} else if ((mode = findMode(syncPulse9msModes, visCode)) != null) {
			pulses = last9msSyncPulses;
			lines = last9msScanLines;
		} else if ((mode = findMode(syncPulse20msModes, visCode)) != null) {
			pulses = last20msSyncPulses;
			lines = last20msScanLines;
		} else {
			if (!lockMode)
				drawLines(0xffff0000, 8);
			return false;
		}
		if (lockMode && mode != currentMode)
			return false;
		robotAnchored = mode instanceof Robot_36_Color || mode instanceof Robot_72_Color;
        if (robotAnchored) {
            long edge = visProbe.robotSyncEnd(shifted + visBeginIndex - demodulatorDelay,
                leaderFreqOffset * 400);
            if (edge >= 0) syncPulseIndex = (int) (edge + demodulatorDelay - shifted);
        }
        pdAnchored = mode.getName().startsWith("PD ");
        rgbAnchored = mode instanceof RGBDecoder;
        rgb5Count = rgb9Count = rgb5Write = rgb9Write = 0;
        pdPulseCount = pdPulseWrite = 0;
        headerTick = shifted + visBeginIndex - demodulatorDelay;
        headerSerial++; predictedLines = 0;
		mode.resetState();
		Arrays.fill(imageBuffer.pixels, 0xff000000);
		imageBuffer.width = mode.getWidth();
		imageBuffer.height = mode.getHeight();
		imageBuffer.line = 0;
		currentMode = mode;
		lastSyncPulseIndex = syncPulseIndex + mode.getFirstSyncPulseIndex();
		currentScanLineSamples = mode.getScanLineSamples();
		lastFrequencyOffset = leaderFreqOffset;
		int oldestSyncPulseIndex = lastSyncPulseIndex - (pulses.length - 1) * currentScanLineSamples;
		if (mode.getFirstSyncPulseIndex() > 0)
			oldestSyncPulseIndex -= currentScanLineSamples;
		for (int i = 0; i < pulses.length; ++i)
			pulses[i] = oldestSyncPulseIndex + i * currentScanLineSamples;
		Arrays.fill(lines, currentScanLineSamples);
		shiftSamples(lastSyncPulseIndex + mode.getFirstPixelSampleIndex());
		drawLines(0xff00ff00, 8);
		drawLines(0xff000000, 10);
		return true;
	}

    /** Score independent prior pulses against 1..4 nominal periods. Absolute indices
     * survive buffer shifts; isolated false pulses do not erase good evidence. */
    private int pdVotes(Mode mode, long latest) {
        int period = mode.getScanLineSamples(), votes = 0;
        for (int i = 0; i < pdPulseCount; i++) {
            long delta = latest - pdPulses[i];
            int multiple = (int) Math.round((double) delta / period);
            if (multiple >= 1 && multiple <= 4 && Math.abs(delta - (long) multiple * period) <= sampleRate / 250)
                votes++;
        }
        return votes;
    }

    private boolean recoverPdPulse(int latestSyncIndex) {
        long absolute = shifted + latestSyncIndex;
        Mode candidate = null;
        int votes = 2; // three independent interval agreements, not three perfect consecutive syncs
        if (!lockMode) for (Mode mode : syncPulse20msModes) {
            int count = pdVotes(mode, absolute);
            if (count > votes) { candidate = mode; votes = count; }
        }
        int currentVotes = pdVotes(currentMode, absolute);
        pdPulses[pdPulseWrite] = absolute;
        pdPulseWrite = (pdPulseWrite + 1) % pdPulses.length;
        pdPulseCount = Math.min(pdPulseCount + 1, pdPulses.length);
        if (candidate != null && candidate != currentMode && (!pdAnchored || votes > currentVotes)) {
            currentMode = candidate;
            currentMode.resetState();
            currentScanLineSamples = currentMode.getScanLineSamples();
            imageBuffer.line = -1; // headerless recovery never creates an aligned frame
            pdAnchored = false;
        }
        if (!currentMode.getName().startsWith("PD ")) return false;
        if (!pdAnchored) {
            if (!lockMode && candidate == null) return false;
            pdAnchored = true;
            lastSyncPulseIndex = latestSyncIndex;
            lastFrequencyOffset = demodulator.frequencyOffset;
            drawLines(0xff00ffff, 4);
        } else {
            int period = currentMode.getScanLineSamples();
            int delta = latestSyncIndex - lastSyncPulseIndex;
            int multiple = (int) Math.round((double) delta / period);
            if (multiple < 0 || multiple > 4 || Math.abs(delta - multiple * period) > sampleRate / 125) {
                // A new phase needs corroboration, so a single noise pulse cannot pull timing.
                if (currentVotes < 3) return false;
                lastSyncPulseIndex = latestSyncIndex;
                predictedLines++;
                drawLines(0xff00ffff, 4);
            } else {
                for (int i = 0; i < multiple; i++) {
                    copyLines(currentMode.decodeScanLine(pixelBuffer, scratchBuffer, scanLineBuffer,
                        scopeBuffer.width, lastSyncPulseIndex + i * period, period, lastFrequencyOffset));
                    if (i > 0) predictedLines++;
                }
                lastSyncPulseIndex = latestSyncIndex;
            }
            lastFrequencyOffset += 0.25f * (demodulator.frequencyOffset - lastFrequencyOffset);
        }
        currentScanLineSamples = currentMode.getScanLineSamples();
        // A manual mode may use one tentative pulse to draw, but only a VIS
        // frame or corroborated line timing may announce a signal to the UI.
        if (imageBuffer.line >= 0 || candidate != null || currentVotes >= 3) syncSerial++;
        shiftSamples(lastSyncPulseIndex + currentMode.getFirstPixelSampleIndex());
        return true;
    }

    private int rgbVotes(Mode mode, long latest, long[] pulses, int count) {
        int period = mode.getScanLineSamples(), votes = 0;
        for (int i = 0; i < count; i++) {
            long delta = latest - pulses[i];
            int multiple = (int) Math.round((double) delta / period);
            if (multiple >= 1 && multiple <= 4 && Math.abs(delta - (long) multiple * period) <= sampleRate / 250)
                votes++;
        }
        return votes;
    }

    /** RGB line phase can be acquired without VIS. Scottie's negative begin index
     * deliberately retains the green/blue samples before its mid-line sync. */
    private boolean recoverRgbPulse(ArrayList<Mode> modes, int latestSyncIndex) {
        boolean five = modes == syncPulse5msModes;
        long[] pulses = five ? rgb5Pulses : rgb9Pulses;
        int count = five ? rgb5Count : rgb9Count;
        int write = five ? rgb5Write : rgb9Write;
        long absolute = shifted + latestSyncIndex;
        Mode candidate = null;
        int votes = 2;
        if (!lockMode) for (Mode mode : modes) if (mode instanceof RGBDecoder) {
            int score = rgbVotes(mode,absolute,pulses,count);
            if (score > votes) {candidate = mode; votes = score;}
        }
        int currentVotes = rgbVotes(currentMode,absolute,pulses,count);
        pulses[write] = absolute;
        write = (write + 1) % pulses.length;
        count = Math.min(count + 1,pulses.length);
        if (five) {rgb5Count=count;rgb5Write=write;} else {rgb9Count=count;rgb9Write=write;}
        if (candidate != null && candidate != currentMode && (!rgbAnchored || votes > currentVotes)) {
            currentMode=candidate;currentMode.resetState();
            imageBuffer.line=-1;rgbAnchored=false;
        }
        if (!(currentMode instanceof RGBDecoder) || !modes.contains(currentMode)) return false;
        if (!rgbAnchored) {
            if (!lockMode && candidate==null) return false;
            rgbAnchored=true;lastSyncPulseIndex=latestSyncIndex;
            lastFrequencyOffset=demodulator.frequencyOffset;
            drawLines(0xff00ffff,4);
        } else {
            int period=currentMode.getScanLineSamples();
            int delta=latestSyncIndex-lastSyncPulseIndex;
            int multiple=(int)Math.round((double)delta/period);
            if (multiple<0 || multiple>4 || Math.abs(delta-multiple*period)>sampleRate/125) {
                if (currentVotes<3) return false;
                lastSyncPulseIndex=latestSyncIndex;predictedLines++;
                drawLines(0xff00ffff,4);
            } else {
                for(int i=0;i<multiple;i++) {
                    copyLines(currentMode.decodeScanLine(pixelBuffer,scratchBuffer,scanLineBuffer,
                        scopeBuffer.width,lastSyncPulseIndex+i*period,period,lastFrequencyOffset));
                    if(i>0) predictedLines++;
                }
                lastSyncPulseIndex=latestSyncIndex;
            }
            lastFrequencyOffset+=.25f*(demodulator.frequencyOffset-lastFrequencyOffset);
        }
        currentScanLineSamples=currentMode.getScanLineSamples();
        // A manual mode may use one tentative pulse to draw, but only a VIS
        // frame or corroborated line timing may announce a signal to the UI.
        if (imageBuffer.line >= 0 || candidate != null || currentVotes >= 3) syncSerial++;
        shiftSamples(lastSyncPulseIndex+currentMode.getFirstPixelSampleIndex());
        return true;
    }

    /** After a validated Robot VIS, an isolated pulse cannot displace the established line grid. */
    private boolean recoverRobotPulse(int latestSyncIndex) {
        int error = latestSyncIndex - lastSyncPulseIndex - currentScanLineSamples;
        if (Math.abs(error) > Math.round(.0025 * sampleRate)) return false;
        copyLines(currentMode.decodeScanLine(pixelBuffer, scratchBuffer, scanLineBuffer,
            scopeBuffer.width, lastSyncPulseIndex, currentScanLineSamples, lastFrequencyOffset));
        lastSyncPulseIndex = latestSyncIndex;
        syncSerial++;
        shiftSamples(lastSyncPulseIndex + currentMode.getFirstPixelSampleIndex());
        return true;
    }

    private void rememberLeaderBreak(int syncPulseIndex) {
        // Keep a real leader break while later noise pulses inside VIS are examined.
        if (leaderBreakIndex <= 0 ||
            visProbe.leaderScore(shifted + syncPulseIndex - demodulatorDelay) >
            visProbe.leaderScore(shifted + leaderBreakIndex - demodulatorDelay) + .1)
            leaderBreakIndex = syncPulseIndex;
    }

	private boolean processSyncPulse(ArrayList<Mode> modes, float[] freqOffs, int[] syncIndexes, int[] lineLengths, int latestSyncIndex) {
        if (robotAnchored && (currentMode instanceof Robot_36_Color || currentMode instanceof Robot_72_Color))
            return modes == syncPulse9msModes && recoverRobotPulse(latestSyncIndex);
        if (modes == syncPulse20msModes) return recoverPdPulse(latestSyncIndex);
        if (recoverRgbPulse(modes,latestSyncIndex)) return true;
        if (currentMode instanceof RGBDecoder) return false;
		for (int i = 1; i < syncIndexes.length; ++i)
			syncIndexes[i - 1] = syncIndexes[i];
		syncIndexes[syncIndexes.length - 1] = latestSyncIndex;
		for (int i = 1; i < lineLengths.length; ++i)
			lineLengths[i - 1] = lineLengths[i];
		lineLengths[lineLengths.length - 1] = syncIndexes[syncIndexes.length - 1] - syncIndexes[syncIndexes.length - 2];
		for (int i = 1; i < freqOffs.length; ++i)
			freqOffs[i - 1] = freqOffs[i];
		freqOffs[syncIndexes.length - 1] = demodulator.frequencyOffset;
		if (lineLengths[0] == 0)
			return false;
		double mean = scanLineMean(lineLengths);
		int scanLineSamples = (int) Math.round(mean);
		if (scanLineSamples < scanLineMinSamples || scanLineSamples > scratchBuffer.length)
			return false;
		if (scanLineStdDev(lineLengths, mean) > scanLineToleranceSamples)
			return false;
		boolean pictureChanged = false;
		if (lockMode || imageBuffer.line >= 0 && imageBuffer.line < imageBuffer.height) {
			if (currentMode != rawMode && Math.abs(scanLineSamples - currentMode.getScanLineSamples()) > scanLineToleranceSamples)
				return false;
		} else {
			Mode prevMode = currentMode;
			currentMode = detectMode(modes, scanLineSamples);
			pictureChanged = currentMode != prevMode
				|| Math.abs(currentScanLineSamples - scanLineSamples) > scanLineToleranceSamples
				|| Math.abs(lastSyncPulseIndex + scanLineSamples - syncIndexes[syncIndexes.length - 1]) > syncPulseToleranceSamples;
		}
		syncSerial++;
		if (pictureChanged) {
			drawLines(0xff000000, 10);
			drawLines(0xff00ffff, 8);
			drawLines(0xff000000, 10);
		}
		float frequencyOffset = (float) frequencyOffsetMean(freqOffs);
		if (syncIndexes[0] >= scanLineSamples && pictureChanged) {
			int endPulse = syncIndexes[0];
			int extrapolate = endPulse / scanLineSamples;
			int firstPulse = endPulse - extrapolate * scanLineSamples;
			for (int pulseIndex = firstPulse; pulseIndex < endPulse; pulseIndex += scanLineSamples)
				copyLines(currentMode.decodeScanLine(pixelBuffer, scratchBuffer, scanLineBuffer, scopeBuffer.width, pulseIndex, scanLineSamples, frequencyOffset));
		}
		for (int i = pictureChanged ? 0 : lineLengths.length - 1; i < lineLengths.length; ++i)
			copyLines(currentMode.decodeScanLine(pixelBuffer, scratchBuffer, scanLineBuffer, scopeBuffer.width, syncIndexes[i], lineLengths[i], frequencyOffset));
		lastSyncPulseIndex = syncIndexes[syncIndexes.length - 1];
		currentScanLineSamples = scanLineSamples;
		lastFrequencyOffset = frequencyOffset;
		shiftSamples(lastSyncPulseIndex + currentMode.getFirstPixelSampleIndex());
		return true;
	}

	public boolean process(float[] recordBuffer, int channelSelect) {
		boolean newLinesPresent = false;
		visProbe.append(recordBuffer, channelSelect);
        boolean syncPulseDetected = demodulator.process(recordBuffer, channelSelect);
		int syncPulseIndex = currentSample + demodulator.syncPulseOffset;
		int channels = channelSelect > 0 ? 2 : 1;
		for (int j = 0; j < recordBuffer.length / channels; ++j) {
			scanLineBuffer[currentSample++] = recordBuffer[j];
			if (currentSample >= scanLineBuffer.length) {
				shiftSamples(currentScanLineSamples);
				syncPulseIndex -= currentScanLineSamples;
			}
		}
		if (syncPulseDetected) {
			switch (demodulator.syncPulseWidth) {
				case FiveMilliSeconds:
					newLinesPresent = processSyncPulse(syncPulse5msModes, last5msFrequencyOffsets, last5msSyncPulses, last5msScanLines, syncPulseIndex);
					break;
				case NineMilliSeconds:
					rememberLeaderBreak(syncPulseIndex);
					newLinesPresent = processSyncPulse(syncPulse9msModes, last9msFrequencyOffsets, last9msSyncPulses, last9msScanLines, syncPulseIndex);
					break;
				case TwentyMilliSeconds:
					rememberLeaderBreak(syncPulseIndex);
					newLinesPresent = processSyncPulse(syncPulse20msModes, last20msFrequencyOffsets, last20msSyncPulses, last20msScanLines, syncPulseIndex);
					break;
				default:
					break;
			}
		}
        if (!newLinesPresent && handleHeader()) {
			newLinesPresent = true;
		}
        if (!newLinesPresent && currentSample > lastSyncPulseIndex + (currentScanLineSamples * 5) / 4) {
			predictedLines++;
			copyLines(currentMode.decodeScanLine(pixelBuffer, scratchBuffer, scanLineBuffer, scopeBuffer.width, lastSyncPulseIndex, currentScanLineSamples, lastFrequencyOffset));
			lastSyncPulseIndex += currentScanLineSamples;
			newLinesPresent = true;
		}

		return newLinesPresent;
	}

    public void finishFinite() {
        if (inputEnded) return;
        inputEnded = true;
        float[] tail = demodulator.finishFrequencies();
        if (currentSample + tail.length > scanLineBuffer.length)
            shiftSamples(lastSyncPulseIndex + currentMode.getFirstPixelSampleIndex());
        System.arraycopy(tail, 0, scanLineBuffer, currentSample, tail.length);
        currentSample += tail.length;
        int required = lastSyncPulseIndex + currentMode.getEndSampleIndex();
        if (imageBuffer.line >= 0 && imageBuffer.line < imageBuffer.height && required <= currentSample)
            copyLines(currentMode.finishScanLine(pixelBuffer, scratchBuffer, scanLineBuffer, scopeBuffer.width,
                lastSyncPulseIndex, currentScanLineSamples, lastFrequencyOffset, currentSample));
    }

	public void setMode(String name) {
		if (rawMode.getName().equals(name)) {
			lockMode = true;
			imageBuffer.line = -1;
			currentMode = rawMode;
			return;
		}
		Mode mode = findMode(syncPulse5msModes, name);
		if (mode == null)
			mode = findMode(syncPulse9msModes, name);
		if (mode == null)
			mode = findMode(syncPulse20msModes, name);

		if (mode == currentMode) {
			lockMode = true;
			return;
		}
		if (mode != null) {
			lockMode = true;
			imageBuffer.line = -1;
			currentMode = mode;
			currentScanLineSamples = mode.getScanLineSamples();
			return;
		}
		lockMode = false;
	}
}
