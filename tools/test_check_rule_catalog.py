import json
import tempfile
import unittest
from pathlib import Path

import check_rule_catalog as tool


def write(root, relative, rules):
    file = root / relative
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(json.dumps({"rules": [{"ruleId": r} for r in rules]}), encoding="utf-8")


class CheckRuleCatalogTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def test_missing_shared_catalog_fails(self):
        ok, lines = tool.check(self.root)
        self.assertFalse(ok)
        self.assertTrue(lines[0].startswith("MISSING"))

    def test_shared_catalog_alone_passes(self):
        write(self.root, tool.SHARED, ["a", "b"])
        ok, lines = tool.check(self.root)
        self.assertTrue(ok)
        self.assertIn("2 rules", lines[0])

    def test_a_different_copy_fails_and_an_identical_copy_is_reported(self):
        write(self.root, tool.SHARED, ["a", "b"])
        write(self.root, "KB_Master_Shapes_Creator/KB_Config/catalogs/Rule_Catalog.json", ["a"])
        write(self.root, "KB_InputPackageProcessor/x/Rule_Catalog.json", ["a", "b"])
        ok, lines = tool.check(self.root)
        self.assertFalse(ok)
        self.assertTrue(any(l.startswith("DIFF") and "KB_Master_Shapes_Creator" in l for l in lines))
        self.assertTrue(any(l.startswith("COPY") and "KB_InputPackageProcessor" in l for l in lines))

    def test_the_old_expanded_catalog_is_reported_but_is_not_a_failure(self):
        write(self.root, tool.SHARED, ["a"])
        write(self.root, "KB_Master_Shapes_Creator/KB_Config/catalogs/Expanded_Rule_Catalog.json", ["x"])
        ok, lines = tool.check(self.root)
        self.assertTrue(ok)
        self.assertTrue(any(l.startswith("OLD") for l in lines))

    def test_generated_folders_are_skipped(self):
        write(self.root, tool.SHARED, ["a"])
        write(self.root, "KB_Master_Shapes_Creator/KB_Work/staging/b1/Rule_Catalog.json", ["x"])
        write(self.root, "KB_InputPackageProcessor/JavaCode/target/classes/Rule_Catalog.json", ["x"])
        ok, lines = tool.check(self.root)
        self.assertTrue(ok)
        self.assertEqual(1, len(lines))


if __name__ == "__main__":
    unittest.main()
