"""Offline oracle: Astropy 8.0.2 / bundled ERFA solar/lunar model; UTC=UT1, airless WGS84.
Install astropy==8.0.2 (BSD-3-Clause); no ephemeris downloads or network in this script.
Output numeric fixtures are CC0-1.0; star source CSV remains HYG CC BY-SA 4.0.
"""
from pathlib import Path
import csv,warnings,json
import astropy,erfa
from astropy.coordinates import EarthLocation,AltAz,SkyCoord,get_body
from astropy.time import Time
from astropy.utils import iers
import astropy.units as u
ROOT=Path(__file__).resolve().parents[3]
iers.conf.auto_download=False; iers.conf.auto_max_age=None
stars=list(csv.DictReader((ROOT/'core/src/main/resources/pointing/stars.csv').open()))
rows=[]
with warnings.catch_warnings():
 warnings.simplefilter('ignore')
 for date in ['2000-03-20T12:00:00','2026-11-17T18:00:00','2050-08-01T04:00:00']:
  for lat,lon,alt in [(41.1579,-8.6291,100),(-33.8688,151.2093,25),(0,0,0),(69.65,18.96,10)]:
   site=EarthLocation(lat=lat*u.deg,lon=lon*u.deg,height=alt*u.m);t=Time(date,scale='utc');t.delta_ut1_utc=0
   frame=AltAz(obstime=t,location=site,pressure=0*u.hPa)
   for name in ['Sun','Moon']:
    h=get_body(name.lower(),t,location=site,ephemeris='builtin').transform_to(frame)
    rows.append([name,date+'Z',lat,lon,alt,h.az.deg,h.alt.deg])
   for s in stars:
    c=SkyCoord(ra=float(s['ra_hours_j2000'])*u.hourangle,dec=float(s['dec_degrees_j2000'])*u.deg,
     pm_ra_cosdec=float(s['pmra_cosdec_mas_year'])*u.mas/u.yr,pm_dec=float(s['pmdec_mas_year'])*u.mas/u.yr,
     distance=1000*u.pc,radial_velocity=0*u.km/u.s,obstime=Time('J2000'),frame='icrs')
    h=c.apply_space_motion(new_obstime=t).transform_to(frame)
    rows.append(['HIP'+s['hip'],date+'Z',lat,lon,alt,h.az.deg,h.alt.deg])
 # Explicit lunar horizon cases would fail by roughly a degree if parallax were omitted.
 site=EarthLocation(lat=41.1579*u.deg,lon=-8.6291*u.deg,height=100*u.m)
 candidates=[]
 for minute in range(0,1440,10):
  t=Time('2026-11-17T00:00:00',scale='utc')+minute*u.min;t.delta_ut1_utc=0
  h=get_body('moon',t,location=site,ephemeris='builtin').transform_to(AltAz(obstime=t,location=site,pressure=0*u.hPa))
  candidates.append((abs(h.alt.deg),t,h))
 _,center,_=min(candidates,key=lambda x:x[0])
 for offset in [-90,-30,30,90]:
  t=center+offset*u.s;t.delta_ut1_utc=0
  h=get_body('moon',t,location=site,ephemeris='builtin').transform_to(AltAz(obstime=t,location=site,pressure=0*u.hPa))
  rows.append(['Moon',t.utc.isot+'Z',41.1579,-8.6291,100,h.az.deg,h.alt.deg])

out=ROOT/'core/src/test/resources/satellite/pointing/sky-astropy.csv'
with out.open('w') as f:
 w=csv.writer(f,lineterminator='\n');w.writerow(['target','utc','latitude','longitude','altitude_m','azimuth_deg','elevation_deg']);w.writerows(rows)
print(json.dumps({'rows':len(rows),'astropy':astropy.__version__,'erfa':erfa.__version__,'airless':True,'UT1_equals_UTC':True,'tolerance_angular_degrees':0.1}))
