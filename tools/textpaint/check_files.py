#!/usr/bin/env python3
"""Run after :core:jar and tools/signal_id/host.py BUILD. Usage: check_files.py BUILD OUTPUT [benchmark]."""
import os
import subprocess
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(root / "tools/adsb"))
from run_pool_tests import artifact

def main():
    build = Path(sys.argv[1]).resolve()
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    kotlin = "org.jetbrains.kotlin"
    jars = [artifact(kotlin, name, "2.1.20") for name in
            ("kotlin-compiler-embeddable","kotlin-stdlib","kotlin-script-runtime")]
    jars += [artifact(kotlin,"kotlin-reflect","1.6.10"),
             artifact("org.jetbrains.intellij.deps","trove4j","1.0.20200330"),
             artifact("org.jetbrains","annotations","13.0"),
             artifact("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0"),
             artifact("com.google.code.gson","gson","2.13.1")]
    cp = os.pathsep.join(map(str,[root/"core/build/libs/core.jar",*jars]))
    out = build / "textpaint-checks.jar"
    subprocess.run([java,"-cp",cp,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
                    "-classpath",cp,"-jvm-target","17","-d",out,Path(__file__).with_name("CheckFiles.kt"), Path(__file__).with_name("RecordingChecks.kt")],check=True)
    subprocess.run([java,"-Xmx192m",f"-Djava.library.path={build}","-cp",str(out)+os.pathsep+cp,
                    "dev.carpathian.sdr.tools.textpaint.CheckFilesKt",*sys.argv[2:]],check=True)

if __name__ == "__main__":
    main()
