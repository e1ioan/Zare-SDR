#!/usr/bin/env python3
"""Build the production Signal ID reader, WP1 pool and protocol JNI for a Linux JDK 17 host."""
import argparse, os, subprocess, sys
from pathlib import Path
from importlib.util import spec_from_file_location, module_from_spec
ROOT=Path(__file__).resolve().parents[2]
spec=spec_from_file_location('adsb_pool_build',ROOT/'tools/adsb/run_pool_tests.py')
shared=module_from_spec(spec);spec.loader.exec_module(shared)
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('build',type=Path)
    mode=p.add_mutually_exclusive_group()
    mode.add_argument('--target-widths',action='store_true',help='run the two identical-IQ AIS width checks through the production owner')
    mode.add_argument('--owner',action='store_true',help='run lifecycle checks against the host Service boundary')
    p.add_argument('manifest',type=Path,nargs='?')
    p.add_argument('results',type=Path,nargs='?')
    args=p.parse_args()
    if args.target_widths and (args.manifest is None or args.results is not None):
        p.error('--target-widths needs the original dual-AIS .sigmf file')
    if args.owner and (args.manifest is None or args.results is None):
        p.error('--owner needs a replay manifest and a result path')
    build=args.build.resolve();build.mkdir(exist_ok=True,parents=True)
    jdk=Path(os.environ['JAVA_HOME'])
    kotlin='org.jetbrains.kotlin'
    deps=[*(shared.artifact(kotlin,n,'2.1.20') for n in ('kotlin-compiler-embeddable','kotlin-stdlib','kotlin-script-runtime')),
        shared.artifact(kotlin,'kotlin-reflect','1.6.10'),shared.artifact('org.jetbrains.intellij.deps','trove4j','1.0.20200330'),
        shared.artifact('org.jetbrains','annotations','13.0'),shared.artifact('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),
        shared.artifact('com.google.code.gson','gson','2.13.1')]
    core=ROOT/'core/build/libs/core.jar'
    if not core.is_file():p.error('Run :core:jar first')
    cp=os.pathsep.join(map(str,[core,*deps]))
    java=str(jdk/'bin/java')
    if args.manifest:
        entry = 'OwnerChecks' if args.owner else 'ReplayKt'
        runner_args = [str(args.manifest), str(args.results)]
        if args.target_widths:
            entry = 'TargetWidthChecks'
            runner_args = [str(args.manifest)]
        subprocess.run([java,'-Xmx512m','-Djava.library.path='+str(build),'-cp',str(build)+os.pathsep+cp,
            'dev.carpathian.sdr.'+entry, *runner_args],check=True)
        return
    libs=build/'protocol-libs'
    subprocess.run(['cmake','-S',str(Path(__file__).parent),'-B',str(libs),'-DCMAKE_BUILD_TYPE=Release'],check=True)
    subprocess.run(['cmake','--build',str(libs),'--parallel','3'],check=True)
    cpp=shared.CPP
    cxx=[os.environ.get('CXX','g++'),'-std=c++17','-O3','-pthread','-shared','-fPIC','-ffp-contract=off',
         '-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux')]
    subprocess.run(cxx+['-DSDR_IQ_POOL_TESTING']+[str(cpp/f) for f in ('wp1_jni.cpp','pool_output_wait_jni.cpp','pool/iq_pool.cpp',
        'consumers/am_consumer.cpp','consumers/vfo_consumer.cpp','consumers/spectrum_consumer.cpp','consumers/m17_pool_consumer.cpp','m17_pool_route_jni.cpp','signal_id/jni.cpp')]+
        [str(Path(__file__).with_name('TestSlots.cpp')),str(ROOT/'native/vendor/dsdcc-dmr/fec.cpp')]+[str(ROOT/'native/m17'/f) for f in ('modem.cpp','frame.cpp')]+[str(libs/name) for name in ('wenet/libzare_wenet.a','horus/libzare_horus.a','libsignal_id_ssdv.a')]+['-lm','-o',str(build/'libsdr_dsp.so')],check=True)
    subprocess.run(cxx+[str(cpp/'adsb_frontend.cpp'),'-o',str(build/'libsdr_adsb.so')],check=True)
    s=(shared.APP/'Wp1Stream.kt').read_text()
    wp=build/'Wp1Native.kt'
    wp.write_text('package dev.carpathian.sdr\n'+s[s.index('internal object Wp1Native'):s.index('/** Acquisition owns')])
    m17=(shared.APP/'M17Reader.kt').read_text()
    native_m17=build/'M17PoolNative.kt'
    start = m17.index('internal object M17PoolNative')
    end = m17.index('\n}', start) + 2
    native_m17.write_text('package dev.carpathian.sdr\n' + m17[start:end] + '\n')
    subprocess.run([java,'-Xmx512m','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler' ,'-no-stdlib','-no-reflect',
        '-jvm-target','17','-classpath',cp,'-d',str(build),str(shared.APP/'PoolRoute.kt'),
        str(shared.APP/'SignalIdReader.kt'),str(native_m17),str(shared.APP/'SignalTargetInput.kt'),str(shared.APP/'SignalIdentification.kt'),str(Path(__file__).with_name('OwnerChecks.kt')),str(Path(__file__).with_name('TargetWidthChecks.kt')),str(wp),str(Path(__file__).with_name('Replay.kt'))],check=True)
if __name__=='__main__':main()
