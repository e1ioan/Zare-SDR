#!/usr/bin/env python3
"""Generate independent fixtures: pip install sgp4==2.25 skyfield==1.53.
No network. Input is the pinned, published Vallado verification TLE/vector data.
"""
import json,sys,pathlib,datetime
from skyfield.api import load,EarthSatellite,wgs84
root=pathlib.Path(__file__).resolve().parents[2]
source=pathlib.Path(sys.argv[1])
lines=(source/'SGP4-VER.TLE').read_text().splitlines()
records={}
for i,l in enumerate(lines):
 if l.startswith('1 '): records[int(l[2:7])]=(l[:69],lines[i+1][:69])
selected={5,4632,6251,8195,14128,24208}
vectors={};cat=0
for l in (source/'tcppver.out').read_text().splitlines():
 if l.endswith('xx'):cat=int(l.split()[0]);continue
 if cat in selected:
  fields=l.split()
  if len(fields)>=7 and len(vectors.setdefault(cat,[]))<5:
   vectors[cat].append([float(x) for x in fields[:7]])
fixtures=[]
for cat,rows in vectors.items():
 a,b=records[cat];fixtures.append(dict(cat=cat,line1=a,line2=b,vectors=rows))
(root/'core/src/test/resources/satellite/vallado.json').write_text(json.dumps(fixtures,indent=2)+'\n')
ts=load.timescale(builtin=True)
a,b=records[6251];sat=EarthSatellite(a,b,'DELTA',ts);obs=wgs84.latlon(41.1579,-8.6291,elevation_m=100)
start=sat.epoch.utc_datetime();end=start+datetime.timedelta(hours=24)
t,events=sat.find_events(obs,ts.from_datetime(start),ts.from_datetime(end),altitude_degrees=0)
passes=[];current={}
for ti,event in zip(t,events):
 if event==0:current={'rise':ti.utc_datetime().isoformat()}
 elif event==1:
  alt,az,d=(sat-obs).at(ti).altaz();current.update(peak=ti.utc_datetime().isoformat(),elevation=alt.degrees)
 elif event==2 and 'rise' in current:
  current['set']=ti.utc_datetime().isoformat();passes.append(current);current={}
look=[]
for seconds in [0,1800,3600,7200]:
 ti=ts.from_datetime(start+datetime.timedelta(seconds=seconds));top=(sat-obs).at(ti);alt,az,d=top.altaz()
 # Independent range-rate dot product in Skyfield's ICRF frame.
 import numpy as np
 rate=np.dot(top.position.km,top.velocity.km_per_s)/d.km
 look.append(dict(time=ti.utc_datetime().isoformat(),azimuth=az.degrees,elevation=alt.degrees,range=d.km,rangeRate=rate))
(root/'core/src/test/resources/satellite/skyfield.json').write_text(json.dumps(dict(line1=a,line2=b,start=start.isoformat(),passes=passes,look=look),indent=2)+'\n')
print('Published vector objects:',len(fixtures),'vectors:',sum(len(f['vectors']) for f in fixtures),'Skyfield passes:',len(passes))

geo=next(f for f in fixtures if f['cat']==24208).copy()
satellite=EarthSatellite(geo['line1'],geo['line2'],'GEO',ts)
point=wgs84.subpoint_of(satellite.at(satellite.epoch))
geo.update(observerLat=point.latitude.degrees,observerLon=point.longitude.degrees)
(root/'core/src/test/resources/satellite/geo.json').write_text(json.dumps(geo,indent=2)+'\n')
