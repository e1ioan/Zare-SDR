"""Host JNI replay, with only the physical AAudio sink replaced."""
import os,sys,subprocess
from pathlib import Path
from rf import iq,wire
import numpy as np
root=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(root/'tools/rate_matrix'))
from packet_matrix import classpath
vectors,results,work=map(lambda x:Path(x).resolve(),sys.argv[1:])
work.mkdir(parents=True,exist_ok=True)
jdk=Path(os.environ['JAVA_HOME'])
cp=classpath()+os.pathsep+str(Path(os.environ['ANDROID_HOME'])/'platforms/android-36/android.jar')
cpp=root/'app/src/main/cpp'
app=root/'app/src/main/java/dev/carpathian/sdr'
def run(*cmd): subprocess.run(list(map(str,cmd)),check=True)
for name,rate,fmt in [('3200',250000,'cu8'),('1600',2048000,'cs16'),('sms',1024000,'cu8'),('privacy',250000,'cu8')]:
    (work/(name+'.iq')).write_bytes(wire(iq(np.fromfile(vectors/(name+'.sym'),np.int8),rate),fmt))
(work/'float.iq').write_bytes(wire(iq(np.fromfile(vectors/'3200.sym',np.int8),1536000),'cf32'))
(work/'live.iq').write_bytes(wire(iq(np.fromfile(vectors/'sms.sym',np.int8),2048000),'cs16')*25)
run('g++','-std=c++17','-O3','-pthread','-fPIC','-shared','-I'+str(jdk/'include'),'-I'+str(jdk/'include/linux'),
    *[cpp/p for p in ('wp1_jni.cpp','pool_output_wait_jni.cpp','pool/iq_pool.cpp','consumers/am_consumer.cpp','consumers/vfo_consumer.cpp',
        'consumers/spectrum_consumer.cpp','m17_pool_route_jni.cpp','consumers/m17_pool_consumer.cpp')],
    root/'native/m17/modem.cpp',root/'native/m17/frame.cpp',root/'tools/m17/audio_sink.cpp','-o',work/'libsdr_dsp.so')
run('cmake','-S',root/'native/m17','-B',work/'speech','-G','Ninja','-DCMAKE_BUILD_TYPE=Release')
run('cmake','--build',work/'speech','-j4')
kt=[app/(p+'.kt') for p in ('NativeAudio','PoolRoute','Wp1Stream','M17Runtime','M17Speech','M17SessionKey','M17Reader','ReceivedTargetRepository')]
run(jdk/'bin/java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17',
    '-classpath',cp,'-d',work/'classes',*kt,root/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders/M17Protocol.kt',root/'core/src/main/kotlin/dev/carpathian/sdr/core/decoders/M17KeyProfile.kt',root/'tools/m17/ReplayCheck.kt',root/'tools/m17/policy_check.kt',root/'tools/m17/guard_check.kt')
run(jdk/'bin/java','-Djava.library.path='+str(work)+os.pathsep+str(work/'speech'),'-cp',str(work/'classes')+os.pathsep+cp,
    'dev.carpathian.sdr.ReplayCheck',vectors,results,work)
