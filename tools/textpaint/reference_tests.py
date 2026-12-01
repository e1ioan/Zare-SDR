#!/usr/bin/env python3
"""Run Ioan's six original reference tests, unchanged, against the current Zare core.jar."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

root=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(root/"tools/adsb"))
from run_pool_tests import artifact

def main(brief):
    source=Path(brief).read_text()
    java=Path(os.environ["JAVA_HOME"])/"bin/java"
    k="org.jetbrains.kotlin"
    jars=[artifact(k,name,"2.1.20") for name in ("kotlin-compiler-embeddable","kotlin-stdlib",
          "kotlin-script-runtime","kotlin-test","kotlin-test-junit")]
    jars += [artifact(k,"kotlin-reflect","1.6.10"),artifact("org.jetbrains.intellij.deps","trove4j","1.0.20200330"),
             artifact("org.jetbrains","annotations","13.0"),artifact("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0"),
             artifact("junit","junit","4.13.2"),artifact("org.hamcrest","hamcrest-core","1.3"),
             artifact("com.google.code.gson","gson","2.13.1")]
    core=root/"core/build/libs/core.jar"
    cp=os.pathsep.join(map(str,[core,*jars]))
    with tempfile.TemporaryDirectory() as work:
        d=Path(work)
        files=[]
        for marker in ("### 6.1","### 6.2","### 6.3","## 8. Tests"):
            body=source.split(marker,1)[1].split("```kotlin\n",1)[1].split("\n```",1)[0]
            path=d/(re.search(r"(?:object|class) (\w+)",body).group(1)+".kt")
            path.write_text(body)
            files.append(path)
        out=d/"reference.jar"
        subprocess.run([java,"-cp",cp,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
                        f"-Xfriend-paths={core}","-jvm-target","17","-classpath",cp,"-d",out,*files],check=True)
        subprocess.run([java,"-cp",str(out)+os.pathsep+cp,"org.junit.runner.JUnitCore",
                        "dev.carpathian.sdr.core.textpaint.TextPaintTest"],check=True)
if __name__=="__main__":
    main(sys.argv[1])
