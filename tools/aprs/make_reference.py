#!/usr/bin/env python3
"""Build test-only Dire Wolf tools from the INCLUDED pinned source and generate fixtures.
No Dire Wolf sources are linked into core/app. Needs Python 3 and GCC on Linux.
Outputs exact PCM16 WAV and raw wire bytes; there is no local modem encoder.
"""
import argparse, hashlib, json, pathlib, subprocess, tempfile, tarfile, wave
ROOT = pathlib.Path(__file__).resolve().parents[2]
PIN = 'de293a1f2526ec6639fe31fa411bd4f2319ecdf4'

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--source', type=pathlib.Path, help='Unmodified Dire Wolf checkout (otherwise use bundled source archive)')
    args = parser.parse_args()
    fixtures = ROOT / 'core/src/test/resources/decoders/aprs'
    packets = (fixtures/'packets.txt').read_text().splitlines()
    with tempfile.TemporaryDirectory(prefix='zare-aprs-oracle-') as tmp:
        tmp = pathlib.Path(tmp)
        source = args.source
        if source is None:
            source = tmp/'direwolf'; source.mkdir()
            bundle=ROOT/'tools/aprs/vendor/direwolf-1.7-test-source.tar.gz'
            assert hashlib.sha256(bundle.read_bytes()).hexdigest() == 'edb537220f7d9718cee92a3236c18921fbf10a39789d7b8a358442f198dcd46b'
            with tarfile.open(bundle) as archive:
                archive.extractall(source, filter='data')
        source = source.resolve()
        if args.source is not None:
            assert subprocess.check_output(['git','-C',str(source),'rev-parse','HEAD'],text=True).strip()==PIN
            subprocess.run(['git','-C',str(source),'diff','--exit-code','HEAD'],check=True)
        listing = (source/'src/CMakeLists.txt').read_text().split('list(APPEND gen_packets_SOURCES')[1].split(')')[0].split()
        common = ['gcc', '-O2', '-D_GNU_SOURCE', '-I'+str(source/'src')]
        misc = [str(source/'external/misc'/x) for x in ['strlcpy.c','strlcat.c']]
        subprocess.run(common + [str(source/'src'/x) for x in listing] + misc + ['-lm','-o',str(tmp/'gen_packets')], check=True)
        subprocess.run(common + [str(ROOT/'tools/aprs/reference_wire.c')] + [str(source/'src'/x) for x in ['ax25_pad.c','fcs_calc.c','textcolor.c']] + misc + ['-lm','-o',str(tmp/'wire')],check=True)
        raw = subprocess.run([str(tmp/'wire')],input=('\n'.join(packets)+'\n').encode(),capture_output=True,check=True).stdout
        (fixtures/'expected-wire.hex').write_bytes(raw)
        for rate, offset, name in [(44100,0,'direwolf-44100.wav'),(48000,0,'direwolf-48000.wav'),(64000,0,'direwolf-64000.wav'),(48000,25,'direwolf-tone-offset.wav')]:
            with wave.open(str(fixtures/name),'wb') as output:
                for index, text in enumerate(packets):
                    target = tmp/f'part-{index}.wav'
                    # gen_packets preserves newlines in its input: submit each packet WITHOUT one.
                    subprocess.run([str(tmp/'gen_packets'),'-r',str(rate),'-m',str(1200+offset),'-s',str(2200+offset),'-o',str(target),'-'],input=text.encode('ascii'),stdout=subprocess.DEVNULL,check=True)
                    with wave.open(str(target),'rb') as part:
                        if index == 0: output.setparams(part.getparams())
                        output.writeframes(part.readframes(part.getnframes()))
        subprocess.run([__import__('sys').executable,str(ROOT/'tools/aprs/test_nfm_tap.py')],check=True)
        manifest = {'oracle':'Dire Wolf 1.7 gen_packets + ax25_pad/fcs_calc', 'revision':PIN, 'kind':'externally synthesized audio, NOT off-air', 'runtime_dependencies':[], 'fixtures':[]}
        for path in sorted(fixtures.glob('*')):
            if path.name == 'PROVENANCE.json': continue
            entry = {'path':path.name,'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'bytes':path.stat().st_size}
            if path.suffix == '.wav':
                with wave.open(str(path),'rb') as f: entry.update(sample_rate=f.getframerate(),channels=f.getnchannels(),frames=f.getnframes(),sample_format='PCM16 LE',rf_center_hz=None)
            entry['origin']='supplemental native NFM from Dire Wolf 64k audio' if path.name.startswith('nfm-') else 'Dire Wolf encoder/reference driver'
            if path.name == 'direwolf-tone-offset.wav': entry['tone_offset_hz']=25
            manifest['fixtures'].append(entry)
        (fixtures/'PROVENANCE.json').write_text(json.dumps(manifest,indent=2)+'\n')
if __name__ == '__main__': main()
