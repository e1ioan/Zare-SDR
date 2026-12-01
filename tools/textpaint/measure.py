#!/usr/bin/env python3
"""Measure the CU8 files written by CheckFiles. Integrate periodograms across +/-10 kHz."""
import json
import sys
import tarfile
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly

def capture(file):
    with tarfile.open(file, "r:") as archive:
        meta = json.load(archive.extractfile("recording.sigmf-meta"))
        data = np.frombuffer(archive.extractfile("recording.sigmf-data").read(), np.uint8)
    assert data.min() > 0 and data.max() < 255, (file, data.min(), data.max())
    iq = ((data.astype(np.float32)-127.5)/127.5).view(np.complex64)
    glob = meta["global"]
    return iq, glob["core:sample_rate"], int(glob["zare:spectrogram"].split("/")[3])

def band_power(x, rate):
    n = 2048
    rows = x[:len(x)//n*n].reshape(-1,n)
    window = np.hanning(n)
    power = np.abs(np.fft.fft(rows*window, axis=1))**2/(n*np.sum(window**2))
    bins = abs(np.fft.fftfreq(n,1/rate)) < 10000
    return power[:,bins].sum(axis=1).mean()*20000/(bins.sum()*rate/n)

def main(root):
    for target in ("RF","NFM"):
        for label in ("clean","20","12","6","0"):
            iq, rate, burst = capture(root/f"{target}-block-{label}.sigmf")
            gap = iq[burst+8192:burst+int(.25*rate)]
            carrier = gap.mean()
            noise = band_power(gap-carrier,rate)
            if target == "NFM":
                signal = abs(carrier)**2
            else:
                powers = [band_power(iq[at:at+burst],rate) for at in range(0,len(iq)-burst+1,int(rate*.4))]
                signal = np.mean(powers)-noise
            observed = 10*np.log10(signal/noise)
            intended = 50 if label == "clean" else int(label)
            print(f"{target:3s} {label:5s} measured {observed:.2f} dB in 20 kHz")
            assert abs(observed-intended) < 1.0, (target,label,observed)
            if label == "clean" and target == "NFM":
                channel = resample_poly(iq,1,16)
                hz = np.angle(channel[1:]*channel[:-1].conj())*(rate/16)/(2*np.pi)
                peak = np.max(abs(hz[20:burst//16-20]))
                print(f"NFM measured peak deviation {peak:.1f} Hz")
                assert 2300 < peak < 2700
                pcm = np.fromfile(root/"WAV-block-clean.wav",dtype="<i2",offset=44,count=400000)
                start = int(.8*48000)
                wav = pcm[start:start+round(burst*48000/rate)]
                ref = resample_poly(wav.astype(np.float64),4,3)[:burst//16-1]
                correlation=np.corrcoef(ref[32:-32],hz[32:len(ref)-32])[0,1]
                print(f"Written NFM discriminator / WAV correlation {correlation:.6f}")
                assert correlation > .98
                # No phase restart at gap/repeat or disk-block boundaries, including the held carrier.
                step=np.abs(np.angle(iq[1:]*iq[:-1].conj()))
                period=burst+round(.4*rate)
                edges=list(range(period,len(iq),period))+list(range(burst,len(iq),period))
                assert max(step[e-1] for e in edges) < .15
                assert np.max(step[np.arange(8192,len(iq),8192)-1]) < .15
    import wave
    with wave.open(str(root/"WAV-block-clean.wav"),"rb") as w:
        pcm=np.frombuffer(w.readframes(w.getnframes()),"<i2").astype(float)/32768
        assert abs(20*np.log10(np.max(abs(pcm)))+3)<.002
        assert not np.any(pcm[:38400])
if __name__ == "__main__":
    main(Path(sys.argv[1]))
