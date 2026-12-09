import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile


SCRIPT = Path(__file__).with_name("package-plugins.py")
SPEC = importlib.util.spec_from_file_location("package_plugins", SCRIPT)
package_plugins = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(package_plugins)


class PackagePluginsLimitsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.sample = self.root / "sample"
        self.sample.mkdir()
        self.manifest = self.sample / "plugin.json"
        self.manifest.write_text(json.dumps({"id": "sample.plugin", "version": "1.0.0"}), encoding="utf-8")
        self.license = self.root / "plugins/sdk/LICENSE"
        self.license.parent.mkdir(parents=True)
        self.license.write_text("fixture SDK license", encoding="utf-8")
        self.output = self.root / "packages"
        self.output.mkdir()
        root = patch.object(package_plugins, "ROOT", self.root)
        root.start()
        self.addCleanup(root.stop)

    def sized_file(self, name, size):
        file = self.sample / name
        file.parent.mkdir(parents=True, exist_ok=True)
        with file.open("wb") as stream:
            stream.truncate(size)
        return file

    def package(self):
        with contextlib.redirect_stdout(io.StringIO()):
            return package_plugins.package_sample(self.sample, self.output)

    def rejected(self, action, message):
        errors = io.StringIO()
        with contextlib.redirect_stderr(errors), self.assertRaises(SystemExit) as failure:
            action()
        self.assertEqual(1, failure.exception.code)
        self.assertIn(message, errors.getvalue())
        self.assertFalse(list(self.output.glob("*.tmp")))

    def test_defaults_match_the_ordinary_plugin_contract(self):
        self.assertEqual(64 * 1024 * 1024, package_plugins.MAX_ARCHIVE_BYTES)
        self.assertEqual(2000, package_plugins.MAX_ENTRIES)
        self.assertEqual(32 * 1024 * 1024, package_plugins.MAX_ENTRY_BYTES)
        self.assertEqual(128 * 1024 * 1024, package_plugins.MAX_TOTAL_BYTES)

    def test_entry_exact32_mib_and_one_byte_overflow(self):
        self.sized_file("payload.bin", 32 * 1024 * 1024)
        self.assertEqual(2, len(list(package_plugins.iter_package_files(self.sample))))
        self.sized_file("payload.bin", 32 * 1024 * 1024 + 1)
        self.rejected(lambda: list(package_plugins.iter_package_files(self.sample)), "单文件超过 32 MiB")

    def test_exact_custom_file_entry_total_and_archive_limits(self):
        self.sized_file("a.bin", 128)
        self.sized_file("b.bin", 32)
        total = 160 + self.manifest.stat().st_size + self.license.stat().st_size
        with patch.multiple(package_plugins, MAX_ENTRIES=4, MAX_ENTRY_BYTES=128, MAX_TOTAL_BYTES=total):
            target = self.package()
            original = target.read_bytes()
            with zipfile.ZipFile(target) as archive:
                self.assertEqual({"plugin.json", "a.bin", "b.bin", "LICENSE.sdk"}, set(archive.namelist()))
                self.assertEqual(total, sum(entry.file_size for entry in archive.infolist()))
            with patch.object(package_plugins, "MAX_ARCHIVE_BYTES", target.stat().st_size):
                self.assertEqual(target, self.package())
            for constant, maximum, message in (
                ("MAX_ENTRIES", 3, "文件数超过 3"),
                ("MAX_TOTAL_BYTES", total - 1, "解压总量超过 128 MiB"),
                ("MAX_ARCHIVE_BYTES", len(original) - 1, "超过 64 MiB"),
            ):
                with self.subTest(limit=constant), patch.object(package_plugins, constant, maximum):
                    self.rejected(self.package, message)
                self.assertEqual(original, target.read_bytes())

    def test_default_package_above_old_file_entry_and_total_budgets(self):
        for index in range(8):
            self.sized_file(f"payload/{index}.bin", 4 * 1024 * 1024 + 1)
        for index in range(592):
            self.sized_file(f"payload/small{index}.bin", 1)
        target = self.package()
        with zipfile.ZipFile(target) as archive:
            self.assertEqual(602, len(archive.infolist()))
            self.assertGreater(sum(entry.file_size for entry in archive.infolist()), 32 * 1024 * 1024)
            self.assertEqual(4 * 1024 * 1024 + 1, archive.getinfo("payload/0.bin").file_size)

    def test_default_file_count_includes_the_sdk_license(self):
        for index in range(1998):
            self.sized_file(f"payload/{index}.bin", 0)
        target = self.package()
        with zipfile.ZipFile(target) as archive:
            self.assertEqual(2000, len(archive.infolist()))
        before = target.read_bytes()
        self.sized_file("payload/overflow.bin", 0)
        self.rejected(self.package, "文件数超过 2000")
        self.assertEqual(before, target.read_bytes())

    def test_symbolic_links_are_rejected_without_reading_the_target(self):
        outside = self.root / "outside"
        outside.write_text("private", encoding="utf-8")
        (self.sample / "link.bin").symlink_to(outside)
        self.rejected(self.package, "不支持符号链接")
        self.assertEqual("private", outside.read_text(encoding="utf-8"))
        self.assertEqual([], list(self.output.iterdir()))


if __name__ == "__main__":
    unittest.main()
