#!/usr/bin/env python3
"""Host-test the actual pure presentation/model functions; no Android/Compose build.
The existing file combines these functions with composables. Extract only its
prefix before @Composable, unchanged, into external test work. Never stub UI.
"""
import argparse,os,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--bridge',type=Path,required=True)
p.add_argument('--jdk',type=Path,required=True)
p.add_argument('--tools',type=Path,required=True)
a=p.parse_args();root=Path(__file__).resolve().parents[2]
w=a.bridge.resolve()/'presentation';w.mkdir(exist_ok=True)
assert not w.is_relative_to(root)
app=root/'app/src/main/java/dev/carpathian/sdr'
source=(app/'DmrLocationsContent.kt').read_text().split('@Composable',1)[0]
source='\n'.join(l for l in source.splitlines() if not l.startswith(('import android.','import androidx.')))
(w/'DmrLocationModel.kt').write_text(source+'\n')
jdk=a.jdk.resolve();tools=a.tools.resolve();bridge=a.bridge.resolve()
cp=os.pathsep.join(map(str,[bridge/'core.jar',bridge/'java-classes',tools/'kotlin-stdlib-2.1.20.jar',tools/'junit-4.13.2.jar',tools/'kotlin-test-2.1.20.jar',tools/'kotlin-test-junit-2.1.20.jar']))
tests=root/'app/src/test/java/dev/carpathian/sdr'
subprocess.run([str(jdk/'bin/java'),'-cp',str(tools/'*'),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
    '-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp,'-d',str(w/'tests.jar'),
    str(w/'DmrLocationModel.kt'),str(app/'DmrMessages.kt'),str(app/'DmrUnverifiedStore.kt'),str(app/'ReceivedMapFocus.kt'),
    str(tests/'DmrUnverifiedStoreTest.kt'),str(tests/'DmrMessageStoreTest.kt'),str(tests/'DmrLocationPresentationTest.kt')],check=True)
subprocess.run([str(jdk/'bin/java'),'-cp',os.pathsep.join([str(w/'tests.jar'),cp,str(tools/'*')]),
    'org.junit.runner.JUnitCore','dev.carpathian.sdr.DmrUnverifiedStoreTest','dev.carpathian.sdr.DmrMessageStoreTest',
    'dev.carpathian.sdr.DmrLocationPresentationTest'],check=True)
