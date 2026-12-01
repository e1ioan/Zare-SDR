#!/usr/bin/env python3
"""Independent pyais fields + pinned gr-ais HDLC/NRZI; supplemental GMSK/IQ.
AIS-catcher must decode the resulting CU8 in the independent oracle step.
This tool NEVER transmits or opens USB/network feeds.
"""
import ast, hashlib, json, pathlib, sys, subprocess, importlib.metadata
import numpy as np
from scipy.signal import resample_poly
from pyais import decode
from pyais.encode import encode_dict
ROOT=pathlib.Path(__file__).resolve().parents[2]
OUT=ROOT/'core/src/test/resources/decoders/ais'

def load_framing(source):
    helper=source/'python/ais/qa_common.py'
    assert hashlib.sha256(helper.read_bytes()).hexdigest()=='1203688de5809cd7387de00bd0425fc4353d6336102f2924fc1dcc62086faab7', 'Unreviewed gr-ais helper revision'
    tree=ast.parse(helper.read_text())
    names={'crc16_x25','bits_lsb_first','stuff_bits','nrzi_encode','hdlc_frame'}
    env={};exec(compile(ast.Module(body=[n for n in tree.body if isinstance(n,ast.FunctionDef) and n.name in names],type_ignores=[]),'<unmodified gr-ais framing helpers>','exec'),env)
    return env

def messages(mmsi):
    base=dict(mmsi=mmsi,lon=-8.6,lat=41.15,speed=12.3,course=87.6,heading=88,second=42,status=5,turn=-5)
    return [dict(base,msg_type=t) for t in [1,2,3,18]]+[
      dict(msg_type=5,mmsi=mmsi,shipname='ZARE TEST',callsign='CTTEST',imo=9234567,ship_type=70,to_bow=45,to_stern=12,to_port=5,to_starboard=6,month=11,day=2,hour=14,minute=30,draught=4.2,destination='PORTO'),
      dict(msg_type=24,partno=0,mmsi=mmsi,shipname='PORTO TEST'),
      dict(msg_type=24,partno=1,mmsi=mmsi,callsign='CTTEST',ship_type=36,to_bow=8,to_stern=2,to_port=1,to_starboard=2),
      dict(base,msg_type=19,shipname='EXTENDED TEST',ship_type=37,to_bow=8,to_stern=2,to_port=1,to_starboard=2),
      dict(msg_type=14,mmsi=mmsi,text='TESTONLY')]

def burst(payload,framing):
    levels=framing['nrzi_encode']([0,1]*16+framing['hdlc_frame'](payload))
    # Supplemental BT=.4 GMSK at 40 samples/symbol, h=.5; no shared decoder constants.
    sps=40;rate=384000
    nrz=np.repeat(2*np.array(levels)-1,sps)
    t=np.arange(-2*sps,2*sps+1)/sps
    sigma=np.sqrt(np.log(2))/(2*np.pi*.4)
    gaussian=np.exp(-t*t/(2*sigma*sigma));gaussian/=sum(gaussian)
    shaped=np.convolve(nrz,gaussian,mode='full')
    # Full convolution is the TRANSMITTER'S Gaussian filter tail, not decoder EOF padding.
    phase=np.cumsum(shaped)*np.pi/(2*sps)
    return np.exp(1j*phase)

def main():
    for package,version in {'pyais':'2.13.3','attrs':'26.1.0','bitarray':'3.12.3','numpy':'2.3.5','scipy':'1.17.0'}.items():
      assert importlib.metadata.version(package)==version, 'Install pinned requirements-test.txt: '+package
    source=pathlib.Path(sys.argv[1]);oracle=pathlib.Path(sys.argv[2])
    framing=load_framing(source)
    OUT.mkdir(parents=True,exist_ok=True)
    reference=decode('!AIVDM,1,1,,B,177KQJ5000G?tO`K>RA1wUbN0TKH,0*5C').to_bitarray().tobytes()
    crc=framing['crc16_x25'](reference)
    (OUT/'published-reference.hex').write_text((reference+bytes([crc&255,crc>>8])).hex()+'\n')
    records=[]
    for channel,mmsi in [('A',211234567),('B',263123456)]:
      for i,data in enumerate(messages(mmsi)):
        nmea=encode_dict(data,talker_id='AIVDM',radio_channel=channel)
        decoded=decode(*nmea);payload=decoded.to_bitarray().tobytes()
        crc=framing['crc16_x25'](payload)
        records.append(dict(channel=channel,index=i,nmea=nmea,wire_hex=(payload+bytes([crc&255,crc>>8])).hex(),payload_hex=payload.hex(),expected=decoded.asdict()))
    inputs=json.loads((OUT/'parser-vectors.json').read_text())
    vectors=[]
    for key,fields in inputs.items():
      payload=decode(*encode_dict(fields,talker_id='AIVDM')).to_bitarray().tobytes()
      crc=framing['crc16_x25'](payload)
      vectors.append(key+'\t'+(payload+bytes([crc&255,crc>>8])).hex())
    (OUT/'parser-vectors.tsv').write_text('\n'.join(vectors)+'\n')
    (OUT/'messages.json').write_text(json.dumps(records,indent=2)+'\n')
    (OUT/'expected-wire.tsv').write_text(''.join(x['channel']+'\t'+x['wire_hex']+'\n' for x in records))
    (OUT/'expected-nmea.tsv').write_text(''.join(x['channel']+'\t'+x['wire_hex']+'\t'+'\t'.join(x['nmea'])+'\n' for x in records))
    duration=1.25
    for rate,name,noise,amp_b,ppm in [(1024000,'dual-1024000',.004,.14,0),(2048000,'dual-2048000',.004,.14,0),(1024000,'impaired-1024000',.015,.055,150),(1024000,'only-A-1024000',.004,.14,0),(1024000,'only-B-1024000',.004,.14,0)]:
      count=int(duration*rate);iq=np.zeros(count,np.complex128);rng=np.random.default_rng(233)
      for entry in records:
        if name.startswith('only-') and entry['channel'] != name.split('-')[1]: continue
        payload=bytes.fromhex(entry['payload_hex']);b=burst(payload,framing)
        # 1.024M/384k=8/3; 2.048M/384k=16/3. No sample-rate relabelling.
        b=resample_poly(b,rate//128000,3)
        if ppm:
          scale=1+ppm/1e6;positions=np.arange(int(len(b)/scale))*scale
          b=np.interp(positions,np.arange(len(b)),b.real)+1j*np.interp(positions,np.arange(len(b)),b.imag)
        start=int((.10+entry['index']*.12)*rate)
        freq=(-25000 if entry['channel']=='A' else 25000)+(350 if ppm else 0)
        amplitude=.24 if entry['channel']=='A' else amp_b
        b=b*amplitude*np.exp(2j*np.pi*freq*np.arange(len(b))/rate+1j*.7)
        iq[start:start+len(b)]+=b
      iq+=noise*(rng.standard_normal(count)+1j*rng.standard_normal(count))
      cu8=np.empty(count*2,np.uint8);cu8[0::2]=np.rint(np.clip(127.5+127.5*iq.real,0,255));cu8[1::2]=np.rint(np.clip(127.5+127.5*iq.imag,0,255))
      path=OUT/(name+'.cu8');cu8.tofile(path)
      command=[str(oracle),'-r','cu8',str(path),'-s',str(rate),'-o','5']
      result=subprocess.run(command,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
      decoded=[]
      for line in result.stdout.splitlines():
        try: decoded.append(json.loads(line))
        except ValueError:pass
      expected=[r for r in records if not name.startswith('only-') or r['channel']==name.split('-')[1]]
      recovered=sorted((d['channel'],decode(*d['nmea']).to_bitarray().tobytes().hex()) for d in decoded)
      assert recovered==sorted((r['channel'],r['payload_hex']) for r in expected), 'Independent IQ oracle payload/channel mismatch'
      by_payload={(r['channel'],r['payload_hex']):r for r in expected}
      for d in decoded:
        raw=decode(*d['nmea']).to_bitarray().tobytes().hex()
        fields=by_payload[(d['channel'],raw)]['expected']
        for key in ['mmsi','lon','lat','speed','course','heading','second','shipname','callsign','imo','ship_type','to_bow','to_stern','to_port','to_starboard','month','day','hour','minute','draught','destination']:
          actual_key='shiptype' if key=='ship_type' else key
          if key not in fields or actual_key not in d:continue
          expected_value=fields[key];actual=d[actual_key]
          if isinstance(expected_value,(int,float)):
            assert abs(float(actual)-float(expected_value))<1e-4, (name,key,actual,expected_value)
          else:assert actual==expected_value, (name,key,actual,expected_value)
      # These are decoder execution wall times, NOT capture UTC; omit rather than
      # attach fabricated reception timestamps to a generated sample clock.
      for d in decoded:
        d.pop('rxtime',None);d.pop('rxuxtime',None)
      (OUT/(name+'.oracle.jsonl')).write_text(''.join(json.dumps(d,sort_keys=True)+'\n' for d in decoded))
      print(name,'oracle exact messages',len(decoded))
    metadata={'kind':'synthetic, NOT off-air','pyais':'2.13.3','gr_ais_commit':'6e90aea2e4773be525b9d2e6b33260a95bd51bc9','ais_catcher_commit':'42e3c297bc57e5487876331f2a5117650b511e26','files':[]}
    for path in sorted(OUT.glob('*')):
      if path.name=='PROVENANCE.json':continue
      item=dict(path=path.name,sha256=hashlib.sha256(path.read_bytes()).hexdigest(),bytes=path.stat().st_size)
      if path.suffix=='.cu8':item.update(sample_format='CU8 interleaved I,Q',sample_rate=2048000 if '2048000' in path.name else 1024000,hardware_center_hz=162000000,sample_zero_utc_millis=None)
      metadata['files'].append(item)
    (OUT/'PROVENANCE.json').write_text(json.dumps(metadata,indent=2)+'\n')
if __name__=='__main__':main()
