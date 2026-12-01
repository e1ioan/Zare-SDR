#!/usr/bin/env python3
"""Independent pinned SSDV encoder/decoder; generated CC0 card, no RF claim."""
import argparse
import os
from pathlib import Path
import subprocess
import tarfile
from PIL import Image

parser = argparse.ArgumentParser()
parser.add_argument('--work', type=Path, required=True)
parser.add_argument('--sanitize', action='store_true')
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
work = args.work.resolve()
work.mkdir(parents=True, exist_ok=True)

def run(command, **kwargs):
    print('+', ' '.join(map(str, command)), flush=True)
    subprocess.run(list(map(str, command)), check=True, **kwargs)

oracle = work / 'oracle'
oracle.mkdir(exist_ok=True)
with tarfile.open(root / 'tools/balloon/ssdv-upstream-d1ceda81.tar.gz') as tar:
    tar.extractall(oracle, filter='data')
run(['gcc','-O2',oracle/'main.c',oracle/'ssdv.c',oracle/'rs8.c','-o',work/'reference'])
image=Image.new('RGB',(320,240))
image.putdata([((x*3+y*7)%256,(x*11+y*2)%256,(x^y)*3%256) for y in range(240) for x in range(320)])
image.save(work/'card.jpg',quality=90,subsampling=2)
for mode in ('normal','nofec'):
    run([work/'reference','-e',*(['-n'] if mode=='nofec' else []),'-c','ZARE','-i','7',work/'card.jpg',work/(mode+'.bin')],stderr=subprocess.DEVNULL)
    run([work/'reference','-d',work/(mode+'.bin'),work/(mode+'-reference.jpg')],stderr=subprocess.DEVNULL)
Image.new('RGB',(4080,4080),(70,100,130)).save(work/'max-input.jpg',quality=90,subsampling=2)
run([work/'reference','-e','-n','-c','ZARE','-i','7',work/'max-input.jpg',work/'max.bin'],stderr=subprocess.DEVNULL)
run([work/'reference','-d',work/'max.bin',work/'max-reference.jpg'],stderr=subprocess.DEVNULL)
flags=['-g','-O1','-fsanitize=address,undefined','-fno-omit-frame-pointer'] if args.sanitize else ['-O2']
for name in ('ssdv','rs8'):
    run(['gcc',*flags,'-DZARE_SSDV_QUIET','-c',root/f'native/ssdv/vendor/{name}.c','-o',work/(name+'.o')])
run(['g++','-std=c++17',*flags,'-Wall','-Wextra',root/'tools/balloon/assembler_test.cpp',root/'native/balloon/ssdv_assembler.cpp',work/'ssdv.o',work/'rs8.o','-o',work/'test'])
env=dict(os.environ, UBSAN_OPTIONS='halt_on_error=1',ASAN_OPTIONS='detect_leaks=0:halt_on_error=1')
run([work/'test',work/'normal.bin',work/'nofec.bin',work],env=env)
for mode in ('normal','nofec','max'):
    assert (work/(mode+'.jpg')).read_bytes()==(work/(mode+'-reference.jpg')).read_bytes(), mode
for file in work.glob('*.jpg'):
    with Image.open(file) as check:
        check.load()
        assert check.size==((4080,4080) if file.name.startswith('max') else (320,240)),file
print('PASS upstream byte comparison (both modes) and all JPEG readability checks')

run(['g++','-std=c++17',*flags,root/'tools/balloon/variable_packet_test.cpp',root/'native/balloon/ssdv_assembler.cpp',work/'ssdv.o',work/'rs8.o','-o',work/'variable-test'])
image.resize((160,112)).save(work/'variant-input.jpg',quality=90,subsampling=2)
for length in [64,128,255]:
    for mode in ['normal','nofec']:
        stem=work/f'variant-{length}-{mode}'
        run([work/'reference','-e','-l',length,*(['-n'] if mode=='nofec' else []),'-c','ZARE','-i','7',work/'variant-input.jpg',str(stem)+'.bin'],stderr=subprocess.DEVNULL)
        run([work/'reference','-d','-l',length,str(stem)+'.bin',str(stem)+'-ref.jpg'],stderr=subprocess.DEVNULL)
        run([work/'variable-test',length,str(stem)+'.bin',str(stem)+'.jpg'],env=env)
        assert Path(str(stem)+'.jpg').read_bytes()==Path(str(stem)+'-ref.jpg').read_bytes()
print('PASS 6 variable-length upstream JPEG byte comparisons')
