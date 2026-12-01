"""Decode two pinned off-air discriminator recordings and three other-protocol controls."""

from pathlib import Path
import re
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
dsdcc = Path(sys.argv[1]).resolve()
samples = dsdcc / "samples"
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    sources = re.search(
        r"set\(dsdcc_SOURCES(.*?)\)", (dsdcc / "CMakeLists.txt").read_text(), re.S
    )[1].split()
    # The reference replaces non-printable bytes in slow headers *before* checking
    # PFCS, including flags and the CRC bytes themselves. Keep raw bytes in this
    # test-only copy and observe the existing independent CRC-success branch.
    code = (dsdcc / "dstar.cpp").read_text()
    old = "m_slowData.radioHeader[m_slowData.radioHeaderIndex] = byte < 32 || byte > 127 ? 46 : byte;"
    assert code.count(old) == 1
    code = code.replace(
        old, "m_slowData.radioHeader[m_slowData.radioHeaderIndex] = byte;"
    )
    marker = '//                std::cerr << "DSDDstar::processSlowDataGroup: DStarSlowDataHeader OK" << std::endl;'
    assert marker in code
    code = code.replace(
        marker,
        "std::fwrite(m_slowData.radioHeader + 27, 1, 12, stdout); std::fputc(10, stdout);",
    )
    (work / "dstar.cpp").write_text("#include <cstdio>\n" + code)
    subprocess.run(
        [
            "c++",
            "-O2",
            "-std=c++17",
            "-I",
            dsdcc,
            *[(work if s == "dstar.cpp" else dsdcc) / s for s in sources],
            here / "field_reference.cpp",
            "-o",
            work / "dsdcc",
        ],
        check=True,
    )
    subprocess.run(
        ["c++", "-O2", "-std=c++17", here / "field.cpp", "-o", work / "receiver"],
        check=True,
    )
    for file, expected in [
        ("dstar_f1zil_1", "F1NSR"),
        ("dstar_f1zil_2", "ALBERTO"),
        ("dmr_it_8", None),
        ("dpmr", None),
        ("ysf_f5zoo", None),
    ]:
        path = samples / (file + ".dis")
        ours = subprocess.check_output([work / "receiver", path], text=True)
        if expected:
            reference = subprocess.check_output(
                [work / "dsdcc", path], stderr=subprocess.DEVNULL
            )
            assert expected.encode() in reference and expected in ours, (
                reference,
                ours,
            )
            assert int(re.search(r"proofs=(\d+)", ours)[1]) > 0
            print("DSDcc independently recovered", expected)
        else:
            assert "initial=0 repeated=0" in ours and "proofs=0" in ours
        print(ours.strip())
