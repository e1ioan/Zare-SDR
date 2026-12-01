#!/usr/bin/env python3
"""Supplemental RF synthesis from independent Dire Wolf audio, through existing NFM.
No padding, source time duplication, decoder implementation or off-air claim.
Needs g++, NumPy. Writes derived WAVs for the Kotlin end-to-end test.
"""
from pathlib import Path
import subprocess, tempfile, wave
import numpy as np
ROOT=Path(__file__).resolve().parents[2]
FIXTURES=ROOT/'core/src/test/resources/decoders/aprs'
with tempfile.TemporaryDirectory(prefix='zare-aprs-nfm-') as work:
    work=Path(work)
    subprocess.run(['g++','-std=c++17','-O2','-I'+str(ROOT/'app/src/main/cpp'),str(ROOT/'tools/aprs/nfm_tap.cpp'),'-o',str(work/'tap')],check=True)
    with wave.open(str(FIXTURES/'direwolf-64000.wav'),'rb') as wav:
        assert wav.getframerate()==64000 and wav.getnchannels()==1
        audio=np.frombuffer(wav.readframes(wav.getnframes()),dtype='<i2').astype(np.float64)/32768
    for rate in [1024000,2048000]:
        count=len(audio)*(rate//64000)
        up=np.interp(np.arange(count)*64000/rate,np.arange(len(audio)),audio)
        phase=np.cumsum(up)*(2*np.pi*2500/rate)
        iq=np.empty(count*2,dtype=np.uint8)
        iq[0::2]=np.rint(127.5+80*np.cos(phase)).astype(np.uint8)
        iq[1::2]=np.rint(127.5+80*np.sin(phase)).astype(np.uint8)
        iq.tofile(work/'input.cu8')
        subprocess.run([str(work/'tap'),str(rate),str(work/'input.cu8'),str(work/'pcm.f32')],check=True)
        pcm=np.fromfile(work/'pcm.f32',dtype='<f4')
        assert len(pcm)==len(audio)
        with wave.open(str(FIXTURES/f'nfm-{rate}.wav'),'wb') as out:
            out.setnchannels(1);out.setsampwidth(2);out.setframerate(64000)
            out.writeframes(np.rint(np.clip(pcm,-1,32767/32768)*32768).astype('<i2').tobytes())
        print(f'Native NFM host test: input {rate} complex samples/s CU8, {count} samples; output {len(pcm)} samples at 64000 Hz')
