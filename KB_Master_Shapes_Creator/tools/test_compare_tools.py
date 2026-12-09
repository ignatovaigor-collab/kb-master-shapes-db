"""Tests for compare_dbs.py and compare_exports.py. Run: python -m unittest test_compare_tools.py (from tools/)."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import compare_dbs

HERE = Path(__file__).parent


class NormalizeTest(unittest.TestCase):
    def test_json_columns_compare_regardless_of_key_order_and_spacing(self):
        a = compare_dbs.normalize("t", ["x_json"], ['{"b": 1, "a": 2}'])
        b = compare_dbs.normalize("t", ["x_json"], ['{"a":2,"b":1}'])
        self.assertEqual(a, b)

    def test_document_json_masks_volatile_keys_only(self):
        cols = ["raw_document_json"]
        a = compare_dbs.normalize("ref_document", cols, ['{"id":"1","created_at":"x","html_enriched_at":"y","code":"A"}'])
        b = compare_dbs.normalize("ref_document", cols, ['{"id":"2","created_at":"z","html_enriched_at":"w","code":"A"}'])
        c = compare_dbs.normalize("ref_document", cols, ['{"id":"2","code":"B"}'])
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)

    def test_enriched_artifact_hash_is_masked_but_other_artifacts_are_not(self):
        cols = ["artifact_type", "sha256", "size_bytes"]
        self.assertEqual(compare_dbs.normalize("ref_source_artifact", cols, ["ENRICHED", "aa", 1]),
                         compare_dbs.normalize("ref_source_artifact", cols, ["ENRICHED", "bb", 2]))
        self.assertNotEqual(compare_dbs.normalize("ref_source_artifact", cols, ["HTML", "aa", 1]),
                            compare_dbs.normalize("ref_source_artifact", cols, ["HTML", "bb", 1]))

    def test_metadata_path_and_time_are_masked(self):
        cols = ["artifact_type", "raw_metadata_json"]
        a = compare_dbs.normalize("ref_source_artifact", cols, ["HTML", '{"absolutePath":"C:/a","modifiedAt":"1","k":1}'])
        b = compare_dbs.normalize("ref_source_artifact", cols, ["HTML", '{"absolutePath":"D:/b","modifiedAt":"2","k":1}'])
        self.assertEqual(a, b)


class CompareExportsTest(unittest.TestCase):
    def run_tool(self, old, new, *extra):
        with tempfile.TemporaryDirectory() as tmp:
            for name, files in (("old", old), ("new", new)):
                for rel, data in files.items():
                    path = Path(tmp, name, rel)
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text(json.dumps(data), encoding="utf-8")
            Path(tmp, "old").mkdir(exist_ok=True)
            Path(tmp, "new").mkdir(exist_ok=True)
            return subprocess.run([sys.executable, str(HERE / "compare_exports.py"),
                                   str(Path(tmp, "old")), str(Path(tmp, "new")), *extra],
                                  capture_output=True, text=True).returncode

    def test_identical_after_default_ignores(self):
        self.assertEqual(0, self.run_tool({"a.json": {"buildId": "x", "v": 1}}, {"a.json": {"buildId": "y", "v": 1}}))

    def test_difference_extra_and_missing_files_fail(self):
        self.assertEqual(1, self.run_tool({"a.json": {"v": 1}}, {"a.json": {"v": 2}}))
        self.assertEqual(1, self.run_tool({"a.json": {}}, {"a.json": {}, "b.json": {}}))
        self.assertEqual(1, self.run_tool({"a.json": {}, "b.json": {}}, {"a.json": {}}))

    def test_machine_path_is_ignored_by_default(self):
        self.assertEqual(0, self.run_tool({"a.json": {"legacyPath": "C:/a", "v": 1}}, {"a.json": {"legacyPath": "D:/b", "v": 1}}))

    def test_extra_ignore_keys(self):
        self.assertEqual(0, self.run_tool({"a.json": {"v": 1, "k": 1}}, {"a.json": {"v": 1, "k": 2}}, "--ignore", "k"))


if __name__ == "__main__":
    unittest.main()
