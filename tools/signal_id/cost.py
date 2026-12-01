#!/usr/bin/env python3
"""Matched unpaced production-pool A/B. Run CPU repeats without the memory-sampling agent."""
import argparse, json, os, statistics, subprocess, sys
from pathlib import Path

p = argparse.ArgumentParser(description=__doc__)
for n in ("baseline", "old_host", "candidate", "new_host", "manifest", "out"):
    p.add_argument(n, type=Path)
a = p.parse_args()
work = a.out.resolve()
work.mkdir(exist_ok=True, parents=True)
j = Path(os.environ["JAVA_HOME"]) / "bin"
src = Path(__file__).with_name("CostSampler.java")
subprocess.run([j / "javac", "-d", work, src], check=True)
(work / "MANIFEST.MF").write_text("Premain-Class: CostSampler\n\n")
agent = work / "agent.jar"
subprocess.run(
    [j / "jar", "cfm", agent, work / "MANIFEST.MF", "-C", work, "CostSampler.class"],
    check=True,
)
records = []
for r in json.loads(a.manifest.read_text()):
    name = r["name"]
    manifest = work / (name + ".json")
    manifest.write_text(json.dumps([r]))
    for i in range(4):
        for label, repo, host in [
            ("227", a.baseline, a.old_host),
            ("candidate", a.candidate, a.new_host),
        ]:
            key = f"{name}-{label}-{i}"
            stats = work / (key + ".memory")
            out = work / (key + ".jsonl")
            options = "-Xms96m -XX:+UseSerialGC"
            if i == 3:
                options += f" -javaagent:{agent}={stats}"
            env = dict(os.environ, JAVA_TOOL_OPTIONS=options)
            with (work / (key + ".log")).open("w") as log:
                subprocess.run(
                    [
                        sys.executable,
                        repo / "tools/signal_id/host.py",
                        host,
                        manifest,
                        out,
                    ],
                    env=env,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                )
            result = json.loads(out.read_text())
            assert (
                result["error"] is None
                and result["card"]["drops"] == 0
                and result["peerFrames"] > 0
            )
            assert result["peerStats"][:2] == [0, 0], result["peerStats"]
            row = dict(
                rate=r["rate"],
                version=label,
                run=i,
                peerFrames=result["peerFrames"],
                tapBytes=result["retainedTapBytes"],
                peerSkips=result["peerStats"][0],
                idSkips=result["card"]["drops"],
            )
            if i == 3:
                row["heapBytes"], row["rssBytes"] = map(int, stats.read_text().split())
            else:
                row.update(cpuMs=result["cpuMs"], wallMs=result["wallMs"])
            records.append(row)
(work / "cost.json").write_text(json.dumps(records, indent=2) + "\n")
for rate in sorted({r["rate"] for r in records}):
    for version in ("227", "candidate"):
        rows = [r for r in records if r["rate"] == rate and r["version"] == version]
        mem = rows[3]
        print(
            rate,
            version,
            "CPU ms",
            statistics.median(r["cpuMs"] for r in rows[:3]),
            "wall ms",
            statistics.median(r["wallMs"] for r in rows[:3]),
            "heap/RSS bytes",
            mem["heapBytes"],
            mem["rssBytes"],
            "tap bytes",
            mem["tapBytes"],
            "peer frames",
            mem["peerFrames"],
            "skips",
            mem["idSkips"],
            mem["peerSkips"],
        )
