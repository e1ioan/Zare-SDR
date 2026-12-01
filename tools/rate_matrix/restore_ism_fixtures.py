"""Reproduce the hash-pinned CU8 test inputs omitted from the source ZIP."""
from pathlib import Path
import hashlib,json
from urllib.request import urlopen
import numpy as np
from scipy.signal import resample_poly
p=Path(__file__).resolve().parents[2]/"core/src/test/resources/decoders/ism"
data=json.loads((p/"PROVENANCE.json").read_text())
def digest(x):return hashlib.sha256(x).hexdigest()
by_name={}
for row in data["records"]:
    name=row["sourceFile"].removesuffix(".cu8")
    if name not in by_name:
        path=data["captures"]["files"][name]
        raw=urlopen("https://raw.githubusercontent.com/merbanan/rtl_433_tests/"+data["captures"]["commit"]+"/"+path+".cu8").read()
        assert digest(raw)==row["sourceSha256"]
        by_name[name]=np.frombuffer(raw,np.uint8).astype(float).reshape(-1,2)-127.5
    x=resample_poly(by_name[name],row["rate"]//2000,125,axis=0)
    iq=np.clip(np.rint(x+127.5),0,255).astype(np.uint8).tobytes()
    assert digest(iq)==row["sha256"],row["file"]
    (p/row["file"]).write_bytes(iq)
    print(row["file"],row["sha256"])
