"""Mark checksum-valid Motorola private voice LC for the headerless privacy profile."""
def apply(root):
    vendor = root / "native/vendor/dsdcc-dmr"
    header = vendor / "dmr.h"
    original = header.read_text()
    field = "bool valid = false, group = false, protectedLc = false;"
    assert original.count(field) == 1
    header.write_text(original.replace(field, field + "\n        bool headerlessPrivate = false;"))
    cpp = vendor / "dmr.cpp"
    original = cpp.read_text()
    old = "const bool voice=(standard && (flco==0 || flco==3)) || motorolaGroup;"
    assert original.count(old) == 1
    # Preserve this distinction across subsequent auxiliary LC fragments.
    new = """const bool headerlessPrivate = bytes[1]==0x10 && !(bytes[0]&0x80) &&
                    flco==3 && (bytes[2]&0x40);
                const bool voice=(standard && (flco==0 || flco==3)) || motorolaGroup || headerlessPrivate;"""
    marker = "info.valid=true;info.contextValid=true;info.auxiliary=false;"
    assert original.count(marker) == 1
    original = original.replace("// Other Motorola opcodes and unknown vendors remain unsupported.",
                                "// Headerless protected Motorola private voice is gated in DmrEngine.")
    cpp.write_text(original.replace(old,new).replace(marker, marker + "\n                    info.headerlessPrivate = headerlessPrivate;"))
