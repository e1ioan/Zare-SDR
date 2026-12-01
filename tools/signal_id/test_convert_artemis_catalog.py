import json
import tempfile
import unittest
from pathlib import Path

from convert_artemis_catalog import convert, convert_record


class ConverterTest(unittest.TestCase):
    def test_documented_shape_only_and_no_media(self):
        record = {"title": "Example amateur waveform", "category": ["Amateur Radio"],
                  "frequency": [{"value": 144800000}, {"value": 145800000}, {"value": "145 MHz"}],
                  "bandwidth": [{"value": 12000}, {"value": 8000}],
                  "modulation": [{"value": "BFSK"}], "description": "not copied",
                  "acf": [{"value": 100}], "audio": {"filename": "audio.ogg"}}
        row = convert_record(record, "123")
        self.assertEqual(row, {"id": "artemis-123", "name": "Example amateur waveform",
                              "reference": "SigID Wiki page 123 (Artemis metadata)",
                              "bandwidthHz": [8000, 12000], "modulation": "2FSK",
                              "frequenciesHz": [[144800000, 144800000], [145800000, 145800000]]})
        self.assertIsNone(convert_record(dict(record, category=["Unclassified"]), "456"))
        self.assertIsNone(convert_record(dict(record, category=["Amateur Radio", "Military"]), "456"))
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / "123"
            directory.mkdir()
            (directory / "signal.json").write_text(json.dumps(record), encoding="utf-8")
            db, scanned = convert(Path(tmp), "test")
            self.assertEqual(scanned, 1)
            self.assertEqual(db["entries"], [row])


if __name__ == "__main__":
    unittest.main()
