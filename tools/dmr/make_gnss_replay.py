#!/usr/bin/env python3
"""Wrap a GENERATED 1.024 MS/s CU8 test vector in ASDRIQ02 for phone replay.
Use only data-gnss-*-1024000.cu8 made by run_data_bridge_validation.py.
The fixed UTC and RF metadata are test metadata, not observed RF.
"""
import argparse, struct
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('generated_cu8',type=Path);p.add_argument('output',type=Path)
a=p.parse_args()
assert a.generated_cu8.name.startswith('data-gnss-') and a.generated_cu8.name.endswith('-1024000.cu8')
b=a.generated_cu8.read_bytes();assert len(b)%2==0 and 0<len(b)<=1024000*60*2
# ReceiverSettings.DemodMode.NFM.nativeId; the app restores this on replay.
# The payload is raw DMR IQ, but its saved receiver mode must also pass the
# app's DMR compatibility check (WFM would reject the Decode DMR action).
nfm_mode_id = 1
h=struct.pack('>8siqiqq?iiii?i?i',b'ASDRIQ02',1024000,433000000,0,123456789,len(b)//2,True,nfm_mode_id,12500,10000,2800,False,-50,False,100000)
assert len(h)==67
with a.output.open('xb') as f:f.write(h);f.write(b)
