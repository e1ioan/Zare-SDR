#!/usr/bin/env python3
"""Rebuild the pinned independent oracle and regenerate fixtures entirely offline
AFTER installing requirements-test.txt and providing a CMake+C++ toolchain.
All vendored archives are verified BEFORE any extraction or execution.
"""
from pathlib import Path
import hashlib, os, shutil, subprocess, sys, tarfile, tempfile
ROOT=Path(__file__).resolve().parents[2]
PINS={
 'AIS-catcher-test-source.tar.gz':'903f3546ced68e9a393363e0489965cc8007d075a038ea9bd7069c25719d4a09',
 'gr-ais-test-source.tar.gz':'2c00844f492b8abb371853ba8a67e18c8493907d8363febe51dd9869fda23164',
 'pyais-2.13.3.tar.gz':'97d1e393aaebc290cbabe34b2f3e89171991529df9a39cf8f5b41c0dfc959a08'}
def main():
    for name,expected in PINS.items():
        assert hashlib.sha256((ROOT/'tools/ais/vendor'/name).read_bytes()).hexdigest()==expected, 'Unknown vendor archive '+name
    cmake=os.environ.get('CMAKE_BIN') or shutil.which('cmake')
    if not cmake:
        try:
            import cmake as package
            cmake=str(Path(package.CMAKE_BIN_DIR)/'cmake')
        except ImportError: raise SystemExit('Set CMAKE_BIN to installed CMake executable')
    with tempfile.TemporaryDirectory(prefix='zare-ais-oracle-') as work:
        work=Path(work);ais=work/'ais';gr=work/'gr';ais.mkdir();gr.mkdir()
        for name,dest in [('AIS-catcher-test-source.tar.gz',ais),('gr-ais-test-source.tar.gz',gr)]:
            with tarfile.open(ROOT/'tools/ais/vendor'/name) as archive:archive.extractall(dest,filter='data')
        flags=['RTLSDR','AIRSPY','SDRPLAY','AIRSPYHF','HACKRF','HYDRASDR','SOXR','ZLIB','SAMPLERATE','ZMQ','PSQL','SQLITE','OPENSSL','NMEA2000','WEBVIEWER']
        subprocess.run([cmake,'-S',str(ais),'-B',str(work/'build'),*['-D'+f+'=OFF' for f in flags]],check=True)
        subprocess.run([cmake,'--build',str(work/'build'),'-j','2'],check=True)
        subprocess.run([sys.executable,str(ROOT/'tools/ais/make_fixtures.py'),str(gr),str(work/'build/AIS-catcher')],check=True)
if __name__=='__main__':main()
