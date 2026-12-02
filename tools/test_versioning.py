"""运行：python3 -m unittest discover -s tools -p 'test_versioning.py' -v"""
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("bump-version.py")
spec = importlib.util.spec_from_file_location("bump_version", SCRIPT)
versioning = importlib.util.module_from_spec(spec)
spec.loader.exec_module(versioning)


class VersioningTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.android = self.root / versioning.ANDROID_VERSION
        self.ime = self.root / versioning.IME_VERSION
        self.android.parent.mkdir(parents=True)
        self.ime.parent.mkdir(parents=True)
        self.android.write_text("# release\nversionName=0.1.63\nversionCode=63\n", encoding="utf-8")
        self.ime.write_text(
            'public static final String PLUGIN_VERSION = "0.3.34";\n'
            'public static final int PROTOCOL = 1;\n', encoding="utf-8",
        )

    def test_semver_rollover(self):
        for level, expected in [("patch", "2.7.10"), ("minor", "2.8.0"), ("major", "3.0.0")]:
            with self.subTest(level=level):
                self.assertEqual(versioning.next_version("2.7.9", level), expected)

    def test_invalid_versions(self):
        for value in ["1.2", "01.2.3", "1.-2.3", "v1.2.3", "1.2.3-beta", "1.2.3\n"]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                versioning.next_version(value, "patch")
        with self.assertRaises(ValueError):
            versioning.next_version("1.2.3", "unknown")

    def test_android_each_level_increments_code_once(self):
        before = self.android.read_text(encoding="utf-8")
        for level, expected in [("patch", "0.1.64"), ("minor", "0.2.0"), ("major", "1.0.0")]:
            with self.subTest(level=level):
                path, text, _ = versioning.prepare_release(self.root, "android", level)
                self.assertEqual(path, self.android)
                self.assertIn(f"versionName={expected}\n", text)
                self.assertIn("versionCode=64\n", text)
                self.assertTrue(text.startswith("# release\n"))
        self.assertEqual(self.android.read_text(encoding="utf-8"), before)

    def test_repeated_releases_and_reversed_field_order(self):
        self.android.write_text("versionCode=63\nversionName=0.1.63\n", encoding="utf-8")
        for level, expected, code in [("minor", "0.2.0", 64), ("patch", "0.2.1", 65), ("major", "1.0.0", 66)]:
            path, text, _ = versioning.prepare_release(self.root, "android", level)
            path.write_text(text, encoding="utf-8")
            self.assertIn(f"versionName={expected}\n", text)
            self.assertIn(f"versionCode={code}\n", text)

    def test_ime_changes_only_version(self):
        android_before = self.android.read_bytes()
        for level, expected in [("patch", "0.3.35"), ("minor", "0.4.0"), ("major", "1.0.0")]:
            with self.subTest(level=level):
                path, text, _ = versioning.prepare_release(self.root, "ime", level)
                self.assertEqual(path, self.ime)
                self.assertIn(f'PLUGIN_VERSION = "{expected}";', text)
                self.assertIn("PROTOCOL = 1;", text)
        self.assertEqual(self.android.read_bytes(), android_before)

    def test_bad_android_config_does_not_write(self):
        for text in [
            "versionName=1.0.0\n",
            "versionName=1.0.0\nversionCode=0\n",
            "versionName=1.0.0\nversionCode=no\n",
            "versionName=1.0.0\nversionCode=2100000000\n",
            "versionName=1.0.0\nversionCode=63\nversionCode=64\n",
            "versionName=bad\nversionCode=63\n",
        ]:
            self.android.write_text(text, encoding="utf-8")
            with self.subTest(text=text), self.assertRaises(ValueError):
                versioning.prepare_release(self.root, "android", "major")
            self.assertEqual(self.android.read_text(encoding="utf-8"), text)

    def test_missing_config_fails(self):
        with self.assertRaises(OSError):
            versioning.prepare_release(self.root / "missing", "android", "patch")

    def test_duplicate_plugin_version_fails(self):
        self.ime.write_text(self.ime.read_text(encoding="utf-8") * 2, encoding="utf-8")
        with self.assertRaises(ValueError):
            versioning.prepare_release(self.root, "ime", "minor")

    def test_cli_dry_run_and_write_without_git(self):
        # 复制到无 .git 的目录，验证版本升级不依赖 Git、也不依赖调用时的工作目录。
        tools = self.root / "tools"
        tools.mkdir()
        script = tools / "bump-version.py"
        script.write_text(SCRIPT.read_text(encoding="utf-8"), encoding="utf-8")
        before = self.android.read_bytes()
        preview = subprocess.run(
            [sys.executable, str(script), "android", "major", "--dry-run"],
            cwd=self.temp.name, capture_output=True, text=True, check=True,
        )
        self.assertIn("1.0.0", preview.stdout)
        self.assertEqual(self.android.read_bytes(), before)
        subprocess.run([sys.executable, str(script), "android", "major"], check=True, capture_output=True)
        self.assertIn("versionName=1.0.0\n", self.android.read_text(encoding="utf-8"))
        self.assertIn("versionCode=64\n", self.android.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
