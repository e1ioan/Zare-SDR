#!/usr/bin/env python3
"""Assert evidence levels, plot provenance, negative outcomes and private capture behavior."""
import argparse,json,math
from pathlib import Path
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('field',type=Path);p.add_argument('goldens',type=Path);p.add_argument('perf',type=Path);a=p.parse_args()
    rows=[json.loads(l) for path in (a.field,a.goldens,a.perf) for l in path.read_text().splitlines()]
    data={r['window']:r['card'] for r in rows}
    assert len(rows)==len(data)
    for r in rows:
        c=r['card'];assert not r['error'] and c and c['drops']==0,r['window']
        assert c['through']-c['first']==c['measured'] and c['measured']<=5*c['plan']['rate']
        for v in c['proofs']:
            assert c['first']<=v['firstSample']<=v['lastSample']<=c['through'],(r['window'],v)
    def proof(name,mode,strength,word):
        q=data[name]['proofs'];assert len(q)==1 and (q[0]['decoder'],q[0]['strength'])==(mode,strength) and word in q[0]['check'],(name,q)
    for name in ('four','one','fading','offset','drift'):
        f=data[name]['features'];assert not data[name]['proofs']
        assert f['count']==(1 if name=='one' else 4) and abs(f['widthMs']-40)<=2,f
        assert (f['spacingMs'] is None if name=='one' else abs(f['spacingMs']-95.7)<=2)
        assert abs(f['highHz']-f['lowHz']-6000)<=600 and abs(f['baud']-6100)<183
        p=f['power'];e=f['excerpt'];t=f['selectedStartMs'];assert p['unit']=='dB' and e['unit']=='kHz'
        assert p['startMs']<=t<=p['startMs']+p['stepMs']*len(p['values']) and len(p['markers'])==f['count']
        assert t-1<=e['startMs']<t+f['widthMs']+1 and any(math.isfinite(y) for y in e['values'])
        assert any(math.isfinite(y) and y>0 for y in e['values']) and any(math.isfinite(y) and y<0 for y in e['values'])
    assert not data['gap']['proofs'] and data['gap']['gaps']==1 and data['gap']['measured']<.3*data['gap']['plan']['rate']
    for r in rows:
        name=r['window'];c=r['card']
        if name.startswith('unknown-digital@'):
            f=c['features'];assert not c['proofs'] and f['family']=='repeating two-level FSK-like bursts' and abs(f['spacingMs']-95.75)<1
            assert abs(f['widthMs']-40)<2 and 5000<f['highHz']-f['lowHz']<6800 and 6050<f['baud']<6300
            assert f['power']['startMs']<=f['selectedStartMs']<=f['power']['startMs']+f['power']['stepMs']*(len(f['power']['values'])-1)
        if name.startswith('DMR-test'):proof(name,'DMR','SYNC','TDMA')
        if name.startswith('ais-live-capture@162000000'):assert not c['proofs']
    for n in ('ads-b-live-test@1090000000+0','ads-b-rsp@1090000000+20'):proof(n,'ADSB','CONFIRMED','CRC-24')
    for n,lane in [('ais-live-capture@161975000+0','A'),('ais-live-capture@162025000+0','B')]:
        proof(n,'AIS','CONFIRMED','FCS');assert data[n]['proofs'][0]['name']=='AIS '+lane
    proof('aprs-analog@446181250+10','APRS','CONFIRMED','parsed APRS')
    proof('ism-rsp1b@433920000+5','ISM','SYNC','without a checksum')
    proof('ism-rsp1b@433920000+15','ISM','CONFIRMED','checksum')
    proof('ism-overlap43','ISM','SYNC','without a checksum')
    for n in ('rs41','rs41-impaired','rs41-offcenter'):proof(n,'RS41','CONFIRMED','STATUS')
    proof('rds-pifmrds','RDS','CONFIRMED','checkwords')
    proof('acars-acarsdec','ACARS','CONFIRMED','BCS')
    for n in ('m17-3200','m17-late'):proof(n,'M17','CONFIRMED','link setup')
    for n,word in [('lc','RS(12,9)'),('terminator','RS(12,9)'),('csbk','CSBK'),('header','data-header')]:
        proof('dmr-'+n,'DMR','CONFIRMED',word)
    for n in ('private','protected','csbk-corrupt'):proof('dmr-'+n,'DMR','SYNC','TDMA')
    for n in ('512-normal','1200-normal','1200-inverted','2400-normal'):
        proof('pocsag-'+n,'POCSAG','SYNC','BCH/parity');assert data['pocsag-'+n]['proofs'][0]['count']==3
    for r in rows:
        if r['window'].startswith('peer-'):
            assert r['peerFrames']>0 and r['peerStats'][:2]==[0,0] and not r['card']['proofs']
    negatives=['noise','silence','cw','two-cw','am','fm','am-speech','fm-speech','ook','adjacent','carrier-on-1090',
         'rs41-adjacent','m17-adjacent','m17-beside-fsk','m17-badlsf','four','one','fading','offset','drift','gap',
         'pocsag-1200-isolated','pocsag-1200-wrong-spacing','pocsag-1200-bad-followup','pocsag-1200-wrong-rate']
    negatives += [n for n in data if n.startswith('ais-live-capture@162000000') or n.startswith('unknown-digital@')]
    negatives += ['aprs-analog@446181250+0','ads-b-rsp@1090000000+0','ism-rsp1b@433920000+0']
    for n in negatives:assert not data[n]['proofs'],(n,data[n]['proofs'])
    duration=sum(data[n]['measured']/data[n]['plan']['rate'] for n in negatives)
    print(f'PASS {len(rows)} windows. {len(negatives)} feature-only/negative windows, {duration:.2f} contiguous IQ seconds, zero false Confirmed or Sync found for every enabled profile.')
if __name__=='__main__':main()
