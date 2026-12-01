#!/usr/bin/env python3
"""Build the production JNI + complete portable core and run bridge/worker tests on a host JVM.
No Gradle, Android packaging, APKs or device access. Run run_data_validation.py first.
Tool jars and generated IQ stay outside source. --download fetches pinned build-only Maven jars.
"""
import argparse, hashlib, json, os, subprocess, sys, urllib.request
from pathlib import Path
from run_handheld_validation import modulate

ROOT = Path(__file__).resolve().parents[2]
TOOLS = Path(__file__).resolve().parent

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--work', type=Path, required=True)
    p.add_argument('--data-work', type=Path, required=True)
    p.add_argument('--jdk', type=Path, required=True)
    p.add_argument('--tools', type=Path, required=True)
    p.add_argument('--cmake', default='cmake')
    p.add_argument('--download', action='store_true')
    p.add_argument('--gnss-capture', type=Path, help='Optional pinned APRS-live.asdriq, private real RF')
    p.add_argument('--private-capture', type=Path, help='Optional checksum-pinned pmr-16-8.asdriq; never distributed')
    p.add_argument('--short-captures', type=Path, nargs=2, help='Optional checksum-pinned d-sms/h-sms ASDRIQ02 recordings')
    a = p.parse_args()
    w, data, jdk, jars = [x.resolve() for x in (a.work, a.data_work, a.jdk, a.tools)]
    for x in (w, data, jars):
        if x.is_relative_to(ROOT): raise SystemExit('Work/tools/fixtures must be outside source')
    w.mkdir(parents=True, exist_ok=True); jars.mkdir(parents=True, exist_ok=True)
    pins = json.loads((TOOLS/'DATA_BRIDGE_TOOLS.json').read_text())
    for entry in pins['jars']:
        dest = jars/entry['name']
        if not dest.exists() and a.download:
            with urllib.request.urlopen(entry['url'], timeout=120) as response:
                dest.write_bytes(response.read())
        if not dest.exists() or hashlib.sha256(dest.read_bytes()).hexdigest() != entry['sha256']:
            raise SystemExit('Missing/mismatched build tool: '+entry['name'])
    reports = []
    env = dict(os.environ, JAVA_HOME=str(jdk))
    def run(cmd, label):
        r = subprocess.run(list(map(str,cmd)), capture_output=True, text=True, env=env)
        (w/(label+'.log')).write_text(r.stdout+r.stderr)
        if r.returncode: print(r.stdout+r.stderr); r.check_returncode()
        reports.append({'case':label,'exitCode':r.returncode})
        print(label+': PASS', flush=True)
        return r.stdout
    java = jdk/'bin/java'
    run([java,'-version'],'java-version')
    classes = w/'java-classes'; classes.mkdir(exist_ok=True)
    run([jdk/'bin/javac','-d',classes,*sorted((ROOT/'core/src/main/java').rglob('*.java'))],'compile-java')
    stdlib = jars/'kotlin-stdlib-2.1.20.jar'
    gson = jars/'gson-2.13.1.jar' # current core SigMF implementation dependency
    orbit = [jars/e['name'] for e in pins['jars'] if e['name'].startswith(('orekit-', 'hipparchus-'))]
    compiler = [java,'-Xmx768m','-XX:MaxMetaspaceSize=512m','-XX:+UseSerialGC','-XX:ActiveProcessorCount=2','-cp',str(jars/'*'),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                '-no-stdlib','-no-reflect','-jvm-target','17']
    core = w/'core.jar'
    run(compiler+['-classpath',os.pathsep.join(map(str,[stdlib,classes,gson,*orbit])),'-d',core,
                  *sorted((ROOT/'core/src/main/kotlin').rglob('*.kt'))],'compile-core')
    tests = w/'tests.jar'
    cp = os.pathsep.join(map(str,[core, classes, stdlib, gson, *orbit, jars/'kotlin-test-2.1.20.jar',
                        jars/'kotlin-test-junit-2.1.20.jar',jars/'junit-4.13.2.jar']))
    run(compiler+['-classpath',cp,'-d',tests,
        *sorted((ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/decoders/voice').glob('*.kt')),
        ROOT/'core/src/test/kotlin/dev/carpathian/sdr/core/DmrAutoCaptureTest.kt',
        TOOLS/'UnverifiedBridgeCheck.kt',TOOLS/'DataBridgeCheck.kt',TOOLS/'DataCaptureCheck.kt',TOOLS/'PrivateSmsCaptureCheck.kt',TOOLS/'GnssCaptureCheck.kt'],'compile-tests')
    cp = os.pathsep.join(map(str,[tests,core,classes,jars/'*']))
    junit = run([java,'-cp',cp,'org.junit.runner.JUnitCore',
        'dev.carpathian.sdr.core.decoders.voice.DmrLocationTest',
        'dev.carpathian.sdr.core.decoders.voice.DmrReceivedCoordinatesTest',
        'dev.carpathian.sdr.core.decoders.voice.VoiceDataHostTest',
        'dev.carpathian.sdr.core.decoders.voice.VoiceHostTest',
        'dev.carpathian.sdr.core.decoders.voice.VoicePlaybackClockTest',
        'dev.carpathian.sdr.core.DmrAutoCaptureTest'],'junit')
    b = w/'build'
    run([a.cmake,'-S',TOOLS,'-B',b,'-DCMAKE_BUILD_TYPE=Release','-DDMR_BUILD_STREAM_JNI=ON'],'configure-jni')
    run([a.cmake,'--build',b,'--target','sdr_dmr','-j4'],'build-jni')
    fixtures=[]
    for profile in ['unicode','protected','dsms-unicode','hsms-unicode']:
        iq=data/f'data-{profile}-ms-1024000.cu8'
        modulate(data/f'vectors/generated-{profile}-ms.dis',iq,1024000,100000)
        fixtures.append({'file':iq.name,'sha256':hashlib.sha256(iq.read_bytes()).hexdigest()})
    for profile in ['valid','terminated','void','zero','south-east','bad-nmea','bad-crc','wrong-port','malformed']:
        for mode in ['ms','bs']:
            iq=data/f'data-gnss-{profile}-{mode}-1024000.cu8'
            modulate(data/f'vectors/generated-gnss-{profile}-{mode}.dis',iq,1024000,100000)
            fixtures.append({'file':iq.name,'sha256':hashlib.sha256(iq.read_bytes()).hexdigest()})
    bridge = run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'DataBridgeCheck',data],'bridge')
    review = run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'UnverifiedBridgeCheck',data],'unverified-bridge')
    if a.gnss_capture:
        run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'GnssCaptureCheck',a.gnss_capture.resolve()],'gnss-capture')
        run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'GnssCaptureCheck',a.gnss_capture.resolve(),'--allow-invalid'],'gnss-capture-legacy-option')
    real_rf = None
    if a.private_capture:
        real_rf = run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'PrivateSmsCaptureCheck',a.private_capture.resolve()],'private-capture').strip()
    incomplete_rf = None
    if a.short_captures:
        incomplete_rf = run([java,'-Xmx1g','-Djava.library.path='+str(b),'-cp',cp,'DataCaptureCheck',*[f.resolve() for f in a.short_captures]],'short-captures').strip()
    report={'incompleteRealRf':incomplete_rf,'realRf':real_rf,'scope':'Host/JVM only; generated fixtures. No Android build or phone execution. Real RF only in the separately identified optional check.',
            'junit':junit.strip(),'bridge':bridge.strip(),'unverified':review.strip(),'runs':reports,'extraFixtures':fixtures,
            'sourceSha256':{str(f.relative_to(ROOT)):hashlib.sha256(f.read_bytes()).hexdigest()
                for folder in [ROOT/'native/dmr',ROOT/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders/voice']
                for f in sorted(folder.glob('*')) if f.is_file()}}
    report['sourceSha256']['app/src/main/cpp/dmr_stream_jni.cpp']=hashlib.sha256((ROOT/'app/src/main/cpp/dmr_stream_jni.cpp').read_bytes()).hexdigest()
    (w/'BRIDGE_RESULT.json').write_text(json.dumps(report,indent=2)+'\n')

if __name__ == '__main__': main()
