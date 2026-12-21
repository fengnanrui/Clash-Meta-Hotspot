import runpy
import unittest
from pathlib import Path

bump = runpy.run_path(str(Path(__file__).resolve().parents[1] / ".github/next-patch.py"))["bump"]


class PatchVersionTest(unittest.TestCase):
    def setUp(self):
        self.build = '    versionName = "1.6.9"\n    versionCode = 211053\n'
        self.doc = '当前项目版本：**1.6.9**\ngit checkout v1.6.9\n子模块固定于 `' + 'a' * 40 + '`\n'

    def test_next_patch_updates_both_version_fields_and_core(self):
        build, doc, tag = bump(self.build, self.doc, "v1.6.9", "b" * 40)
        self.assertEqual(tag, "v1.6.10")
        self.assertIn('versionName = "1.6.10"', build)
        self.assertIn('versionCode = 211054', build)
        self.assertEqual(doc.count('1.6.10'), 2)
        self.assertIn('b' * 40, doc)

    def test_stale_latest_release_cannot_reuse_a_version(self):
        with self.assertRaises(ValueError):
            bump(self.build, self.doc, "v1.6.8", "b" * 40)

    def test_ambiguous_version_code_stops_publication(self):
        with self.assertRaises(ValueError):
            bump(self.build + "    versionCode = 42\n", self.doc, "v1.6.9", "b" * 40)

    def test_release_does_not_depend_on_readme_layout(self):
        build, doc, tag = bump(self.build, "# Changed heading", "v1.6.9", "b" * 40)
        self.assertEqual(tag, "v1.6.10")
        self.assertEqual(doc, "# Changed heading")
