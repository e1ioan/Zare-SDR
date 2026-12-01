"""Replay the existing independent MMDVM SMS burst fixture through the pool and compare source-clock events."""
import argparse,json,re,sys
from pathlib import Path
from packet_matrix import ROOT,run
sys.path.insert(0,str(ROOT/"tools/dmr"))
from run_pool_validation import modulate
p=argparse.ArgumentParser()
p.add_argument("work",type=Path)
p.add_argument("--cells",type=Path,required=True)
p.add_argument("--fixture",type=Path,required=True)
a=p.parse_args()
w=a.work.resolve()
rates=[int(r) for d,r,s,_ in [l.split("\t") for l in a.cells.read_text().splitlines()[1:]] if d=="DMR" and s=="eligible"]
ref=None
for rate in [1024000]+[r for r in rates if r!=1024000]:
    iq=w/"matrix.cu8"
    modulate(a.fixture.resolve(),iq,rate,100000,False,True)
    output=run([w/"dmr_pool_test",iq,rate,100000,4032,0,0,w/"speech.raw"],True)
    summary=dict(re.findall(r"(\w+)=(-?\d+)",output))
    assert int(summary["data"])==3 and int(summary["speech"])==0,(rate,summary)
    origin=(1<<32)+17
    run([w/"dmr_data_probe",iq,rate,433000000,433100000,w/"events.jsonl",4032,origin])
    events=[json.loads(l) for l in (w/"events.jsonl").read_text().splitlines()]
    assert len(events)==3 and all(e["text"]=="DATA TEST 001" and e["source"]==12345 and e["destination"]==54321 and e["validation"]==15 for e in events)
    times=[(e[k]-origin)/rate for e in events for k in ("firstSample","lastSample")]
    if ref is None:ref=summary["dataDigest"],times
    assert summary["dataDigest"]==ref[0],(rate,summary,ref)
    delta=max(abs(x-y) for x,y in zip(times,ref[1]))
    assert delta<=.001,(rate,delta)
    print(f"PASS DMR {rate} frames=3 digest={ref[0]} max_delta_us={delta*1e6:.1f}",flush=True)
