#!/usr/bin/env python3
"""Host-only production CS16 pool -> JNI -> VoiceHost, irregular blocks and EOF.
Run run_data_validation.py, the crypto fixture suites, and run_data_bridge_validation.py first.
No Android packaging, keys or private IQ are included in the handoff.
"""
import argparse,json,os,subprocess
from pathlib import Path
from run_pool_validation import modulate

ROOT=Path(__file__).resolve().parents[2]
def main():
    p=argparse.ArgumentParser(description=__doc__)
    for name in ['work','fixtures','bridge','build','jdk','jars']:p.add_argument('--'+name,required=True,type=Path)
    p.add_argument('--capture-data',type=Path);p.add_argument('--capture-meta',type=Path)
    a=p.parse_args();w=a.work.resolve();w.mkdir(parents=True,exist_ok=True)
    if w.is_relative_to(ROOT):p.error('work must be outside source')
    t=ROOT/'tools/dmr';app=ROOT/'app/src/main/java/dev/carpathian/sdr';jars=a.jars.resolve()
    java=a.jdk.resolve()/'bin/java';output=w/'cs16-check.jar'
    cp=os.pathsep.join(map(str,[a.bridge.resolve()/'core.jar',a.bridge.resolve()/'java-classes',jars/'kotlin-stdlib-2.1.20.jar',jars/'gson-2.13.1.jar']))
    subprocess.run([str(java),'-cp',str(jars/'*'),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',str(output),
        *map(str,[app/'PoolRoute.kt',app/'DmrPoolRoute.kt',app/'DmrPoolNative.kt',
                  t/'DmrPoolBridgeCheck.kt',t/'DmrCs16ReplayCheck.kt'])],check=True)
    rows=[]
    def run(raw,rate,center,channel,expected,algorithm=None):
        cmd=[str(java),'-Xmx1g','-Djava.library.path='+str(a.build.resolve()),'-cp',str(output)+os.pathsep+cp,
             'dev.carpathian.sdr.DmrCs16ReplayCheck',str(raw),str(rate),str(center),str(channel),expected]
        if algorithm:cmd.append(str(algorithm))
        r=subprocess.run(cmd,capture_output=True,text=True)
        label=f'{expected}-{rate}-{len(rows)}';(w/(label+'.stderr')).write_text(r.stderr)
        (w/(label+'.stdout')).write_text(r.stdout);r.check_returncode()
        print(r.stdout.strip(),flush=True);rows.append(dict(case=label,result=r.stdout.strip()))
    for rate in [2000000,5120000]:
        for name,expected,algorithm in [('dmr_it_8','voice',None),('ms','sms',None),('dsms-ms','sms',None),
                                      ('hsms-ms','sms',None),('gnss-valid-ms','rmc',None),
                                      ('aes','keyed',0x25),('aes128','keyed',0x24),('arc4','keyed',0x21)]:
            src=a.fixtures/(name+'.dis') if name in ['dmr_it_8','aes','aes128','arc4'] else a.fixtures/'vectors'/('generated-'+name+'.dis')
            raw=w/'generated.cs16';modulate(src,raw,rate,100000,True,name!='dmr_it_8')
            run(raw,rate,433000000,433100000,expected,algorithm)
            raw.unlink()
    if a.capture_data or a.capture_meta:
        if not(a.capture_data and a.capture_meta):p.error('capture requires both data and metadata')
        m=json.loads(a.capture_meta.read_text());assert m['global']['core:datatype']=='ci16_le'
        rate=int(m['global']['core:sample_rate']);center=int(m['captures'][0]['core:frequency'])
        offset=int(m['global'].get('zare:receiver',{}).get('offsetHz',0))
        run(a.capture_data.resolve(),rate,center,center+offset,'muted')
    (w/'CS16_BRIDGE_RESULT.json').write_text(json.dumps(dict(scope='Host generated cases; optional real RF is a muted rejection check, no decryption/phone acceptance',cases=rows),indent=2)+'\n')
if __name__=='__main__':main()
