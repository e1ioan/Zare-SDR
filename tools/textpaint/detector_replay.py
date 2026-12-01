#!/usr/bin/env python3
"""Compile and run the production detector against WAV files or 8 kHz raw .s16 recordings. Usage: detector_replay.py BUILD FILE... after :core:jar."""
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
    build.mkdir(parents=True, exist_ok=True)
    nfm = sys.argv[2:3] == ["--nfm"]
    runner = "NfmTapReplay" if nfm else "DetectorReplay"
    sources = [Path(__file__).with_name(runner + ".kt")]
    if nfm:
        sources.append(build / "Wp1Native.kt")  # tools/signal_id/host.py BUILD
    out = build / (runner + ".jar")
    subprocess.run([java,"-cp",cp,"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
                    "-classpath",cp,"-jvm-target","17","-d",out,*sources],check=True)
    subprocess.run([java,"-Xmx192m",f"-Djava.library.path={build}","-cp",str(out)+os.pathsep+cp,
                    "dev.carpathian.sdr.tools.textpaint." + runner + "Kt",*sys.argv[3 if nfm else 2:]],check=True)

if __name__ == "__main__":
    main()
