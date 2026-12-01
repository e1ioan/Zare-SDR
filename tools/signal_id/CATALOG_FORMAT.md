# Standalone Signal ID reference database (v1)

The application ships no catalog. The operator chooses a separately distributed UTF-8 JSON
file in Identify signal → three-dot menu → Import database (or Replace database). The menu
shows whether a database is imported, its title, revision, entry count, and import status.
It is also available in a completed Signal ID result. The app validates the entire file before atomically replacing its private
copy. Subsequent starts work offline. Cancel, parse errors, I/O failures, or an unsupported
version preserve the previous valid catalog. No persistent document permission or network
request is needed. The file is not part of the receiver settings/backup or decoder history.

The Zare format is metadata only. It neither imports executable code nor opens arbitrary
SQLite databases, compressed archives, sound, images, URLs, or IQ files.

```json
{
  "format": "zare-signal-catalog",
  "version": 1,
  "title": "My signal references",
  "revision": "1",
  "entries": [
    {
      "id": "example-2fsk",
      "name": "Example 2-FSK signal",
      "modulation": "2FSK",
      "bandwidthHz": [6000, 10000],
      "symbolRateBd": 1200,
      "frequenciesHz": [[430000000, 440000000]],
      "repeatMs": 100,
      "reference": "Technical standard or source URL"
    }
  ]
}
```

The example is illustrative, not a named protocol. Only `id` (unique ASCII identifier) and
`name` are mandatory per entry, but at least one of `modulation`, `bandwidthHz`,
`symbolRateBd`, or `repeatMs` must be present. Other fields are optional; omit unknowns.
Bands are inclusive ranges in Hz; a nominal discrete frequency uses equal endpoints.
Bandwidths are approximate occupied RF bandwidth ranges, not receiver-filter widths.
`repeatMs` refers to actual recurring burst starts, not arbitrary autocorrelation peaks,
TDMA symbols or packet lengths. `reference` is attribution text only (not an automatic link).
Bounds: 2 MiB, 2048 entries, 32 frequency ranges per entry. Values must be finite, positive,
and ordered. Duplicates and unknown fields are rejected. Version 1 is the only accepted version.

## Evidence model

Results from the imported catalog are always reference candidates, never confirmed or sync
proof. Display the best five only if at least one measured physical cue and two total cues
agree. Frequency is weak context (never sufficient alone). A measured bandwidth or two-level
FSK symbol-rate contradiction rejects the candidate. The display width is not used as OBW.
The current narrow 128-point bandwidth analysis has 500 Hz bin spacing; the wide analysis
uses original-rate 2048-point FFT bins. Sub-resolution entries (e.g. FT8) cannot be inferred
from their bandwidth yet. Missing features are not invented. Generic modulation families and
reference bandwidth/frequency alone are not proof of a protocol. Existing native protocol
validators and decoder activation are untouched. Show no reference shortlist when actual
protocol evidence exists; do not retune, activate a decoder, store messages, or change the
observation from reference candidates.

## Starter file and Artemis interoperability

`Zare-signal-catalog-v1.json` is delivered separately, with independently curated civilian
and amateur reference ranges and attribution to public standards, WSJT-X, fldigi, and
individual SigID Wiki pages. It is not the complete Artemis collection. Approximate ranges
are descriptive and actual occupied bandwidth depends on conditions and implementation.
No contributed audio, images, article prose or database dump is distributed. Confirm data
redistribution permissions before distributing another publisher's catalog in its entirety.

For an authorized local copy of Artemis's documented source JSON tree (not the media/SQLite
release archive), `convert_artemis_catalog.py` converts metadata of public civilian/amateur
categories without copying descriptions/media. It does not download anything. The documented
schema is at https://github.com/AresValley/Artemis-Database; the actual upstream archive was
not available in this environment, so compatibility is tested against the documented record
shape only, not claimed for unverified future release schemas. The converter preserves
numeric nominal frequencies as individual points, ignores ambiguous units/unknown fields,
and does not translate ACF peaks into burst timing or invent baud rates.

```sh
python3 tools/signal_id/convert_artemis_catalog.py /path/to/Artemis-Database/static my-catalog.json --revision 'Artemis v74'
```

Import `my-catalog.json` in the app. The source files are never changed. Future catalog updates
can be distributed independently of Zare APKs.
