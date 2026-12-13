import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "app/src/main/assets/aicode/chroot/mirrors.sh"
HUAWEI = "mirrors.huaweicloud.com"
DEB = "deb http://deb.debian.org/debian bookworm main\n"
APK = "https://dl-cdn.alpinelinux.org/alpine/v3.21/main\n"


class ChrootMirrorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.etc = self.root / "etc"
        self.parts = self.etc / "apt/sources.list.d"
        self.parts.mkdir(parents=True)
        self.base = self.etc / "apt/sources.list"
        self.apk = self.etc / "apk/repositories"
        self.apk.parent.mkdir()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.log = self.root / "calls"
        self.log.touch()
        self.shell = shutil.which("sh")
        text = SCRIPT.read_text().replace("/etc", str(self.etc)).replace("/usr/lib", str(self.root / "usr/lib"))
        text = text.replace(f"..{self.root}/usr/lib", "../usr/lib")
        for command in ("apt-get", "curl", "wget"):
            text = text.replace(command, "mock_" + command.split("-")[0])
        (self.root / "mirrors.sh").write_text(text)
        for name in "awk cat cmp cp date mkdir mv readlink rm sha256sum stat tr".split():
            (self.bin / name).symlink_to(shutil.which(name))
        self.mocks = r'''
record() { printf '%s\n' "$*" >> "$LOG"; echo private-token >&2; }
uname() { echo aarch64; }
dpkg() { echo "${ARCH:-arm64}"; }
mock_curl() { record curl "$@"; printf '%s' "${HTTP:-200}"; }
mock_wget() { record wget "$@"; return "${NETWORK:-0}"; }
mock_apt() { record apt-get "$@"; echo private-token; return "${UPDATE:-0}"; }
apk() { record apk "$@"; echo private-token; return "${UPDATE:-0}"; }
'''
        self.os_release("debian")

    def os_release(self, distro):
        (self.etc / "os-release").write_text(f'ID="{distro}"\nVERSION_ID=3.21.4\nVERSION_CODENAME=noble\n')

    def invoke(self, answer, status=0, pm="apt", *, source_only=False, **options):
        self.log.write_text("")
        command = self.mocks + '''
chroot_confirm() {
    printf 'CONFIRM %s\\n' "$1"
    [ -z "${CONFLICT:-}" ] || printf '# external\\n' >> "$CONFLICT"
    [ -z "${NEW_FILE:-}" ] || printf 'unrecognized\\n' > "$NEW_FILE"
    IFS= read -r reply && [ "$reply" = y ]
}
. ./mirrors.sh
'''
        if not source_only:
            command += 'chroot_mirror_menu\n'
        env = dict(PATH=str(self.bin), HOME=str(self.root), CHROOT_HOME=str(self.root), PMGR=pm,
                   LOG=str(self.log), LANG="C", **options)
        result = subprocess.run([self.shell, "-eu", "-c", command], text=True, input=answer,
                                cwd=self.root, env=env, capture_output=True, timeout=5)
        output = result.stdout + result.stderr
        self.assertNotIn("private-token", output)
        self.assertEqual(status, result.returncode, output)
        return output

    def backups(self, source):
        return list(self.etc.rglob(".aicode-mirror-*/**/" + source.name))

    def test_source_and_passive_choices_do_not_connect_or_write(self):
        self.base.write_text(DEB)
        self.assertEqual("", self.invoke("", source_only=True))
        for answer, status in [("0\n", 0), ("\n", 0), ("q\n", 2), ("", 2), ("22\n", 1),
                               ("1\nn\n", 2), ("2\nn\n", 2)]:
            with self.subTest(answer=answer):
                out = self.invoke(answer, status)
                self.assertIn("网络检测", out)
                self.assertEqual("", self.log.read_text())
                self.assertEqual(DEB, self.base.read_text())
                self.assertEqual([], list(self.etc.rglob(".aicode*")))
                if answer == "2\nn\n":
                    for value in (HUAWEI, "debian", str(self.base), "备份"):
                        self.assertLess(out.index(value), out.index("CONFIRM"))

    def test_network_is_explicit_public_and_read_only(self):
        self.os_release("ubuntu")
        self.base.write_text("deb https://private-token@ex.invalid/repo suite main\n")
        out = self.invoke("1\ny\n")
        self.assertIn("CONFIRM", out)
        self.assertIn("/ubuntu-ports/dists/noble/Release", self.log.read_text())
        self.assertNotIn("private-token", self.log.read_text())
        self.assertNotIn("update", self.log.read_text())
        self.invoke("1\ny\n", 1, HTTP="403", NETWORK="1")
        self.os_release("alpine")
        self.invoke("1\ny\n", pm="apk")
        self.assertIn("/alpine/v3.21/main/aarch64/APKINDEX.tar.gz", self.log.read_text())
        self.mocks += 'unset -f mock_curl\n'
        self.invoke("1\ny\n", pm="apk")
        self.assertIn("wget ", self.log.read_text())
        self.mocks += 'unset -f mock_wget\n'
        self.invoke("1\ny\n", 1, pm="apk")
        self.assertEqual("", self.log.read_text())
        self.assertEqual([], list(self.etc.rglob(".aicode*")))

    def test_alpine_tags_comments_third_party_and_official(self):
        self.os_release("alpine")
        extra = "# " + APK + "https://private-token@ex.invalid/alpine/edge/main\n# 中文注释不补换行"
        first = APK + "  @edge\thttp://dl-cdn.alpinelinux.org/alpine/edge/testing  # keep\n"
        self.apk.write_text(first + extra)
        self.apk.chmod(0o640)
        self.invoke("3\ny\n", pm="apk")
        expected = first.replace("dl-cdn.alpinelinux.org", "mirrors.tuna.tsinghua.edu.cn")
        self.assertEqual(expected + extra, self.apk.read_text())
        self.assertEqual(0o640, self.apk.stat().st_mode & 0o777)
        self.assertEqual("apk update\n", self.log.read_text())
        self.assertEqual([first + extra], [p.read_text() for p in self.backups(self.apk)])
        self.invoke("7\ny\n", pm="apk")
        self.assertEqual(first + extra, self.apk.read_text())

    def test_debian_list_and_deb822_preserve_signature_and_other_fields(self):
        prefix = "deb-src [arch=arm64 signed-by=/keys/debian.gpg]\t"
        original = DEB + prefix + "https://security.debian.org/debian-security/ bookworm-security main # keep\n"
        extra = "# " + DEB + "deb https://deb.debian.org.example/debian bookworm main\n" + \
                "deb https://mirrors.aliyun.com/docker-ce/linux/debian bookworm stable\n"
        self.base.write_text(original + extra)
        self.base.chmod(0o600)
        src = self.parts / "debian.sources"
        active = ("Types: deb deb-src\nURIs:  https://deb.debian.org/debian/\nSuites: bookworm bookworm-updates\n"
                  "Components: main contrib\nSigned-By:\n -----BEGIN PGP PUBLIC KEY BLOCK-----\n .\n private-token\n"
                  " -----END PGP PUBLIC KEY BLOCK-----\n")
        disabled = "\nEnabled: no\n" + active
        src.write_text(active + disabled)
        self.invoke("2\ny\n")
        self.assertEqual(original.replace("deb.debian.org", HUAWEI).replace("security.debian.org", HUAWEI) + extra,
                         self.base.read_text())
        self.assertEqual(active.replace("deb.debian.org", HUAWEI) + disabled, src.read_text())
        self.assertEqual(0o600, self.base.stat().st_mode & 0o777)
        self.assertIn("--error-on=any", self.log.read_text())
        self.invoke("7\ny\n")
        self.assertEqual(original + extra, self.base.read_text())
        self.assertEqual(active + disabled, src.read_text())

    def test_multiline_deb822_and_conflicting_uris(self):
        release = self.root / "usr/lib/os-release"
        release.parent.mkdir(parents=True)
        (self.etc / "os-release").rename(release)
        (self.etc / "os-release").symlink_to("../usr/lib/os-release")
        src = self.parts / "debian.sources"
        data = ("Types: deb\r\nURIs:\r\n  https://deb.debian.org/debian/\r\n  https://private-token.example/\r\n"
                "# https://deb.debian.org/debian/\r\nSuites: bookworm\r\nComponents: main\r\n")
        src.write_bytes(data.encode())
        self.invoke("2\ny\n")
        self.assertEqual(data.replace("deb.debian.org", HUAWEI, 1).encode(), src.read_bytes())
        for duplicate in ("https://mirrors.aliyun.com/debian/", "https://deb.debian.org/debian/\r\nURIs: https://other.invalid"):
            src.write_bytes(data.replace("https://private-token.example/", duplicate).encode())
            self.invoke("2\ny\n", 1)
            self.assertEqual("", self.log.read_text())

    def test_ubuntu_arm_ports_and_arch_specific_security(self):
        self.os_release("ubuntu")
        src = self.parts / "ubuntu.sources"
        ports = ("Types: deb\nURIs: http://ports.ubuntu.com/ubuntu-ports/\nSuites: noble noble-security\n"
                 "Components: main universe\nSigned-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n")
        src.write_text(ports)
        foreign = "deb [arch=amd64] http://security.ubuntu.com/ubuntu noble-security main\n"
        self.base.write_text(foreign)
        self.invoke("4\ny\n")
        self.assertEqual(ports.replace("ports.ubuntu.com", "mirrors.ustc.edu.cn"), src.read_text())
        self.invoke("7\ny\n")
        self.assertEqual(ports, src.read_text())
        self.assertEqual(foreign, self.base.read_text())

    def test_unsupported_and_unchanged_do_not_run_update(self):
        self.base.write_text(DEB)
        self.invoke("7\n")
        self.assertEqual("", self.log.read_text())
        self.invoke("2\ny\n", 1, pm="other")
        self.os_release("mint")
        self.invoke("2\ny\n", 1)
        self.os_release("debian")
        for text in ("# " + DEB, "deb https://private-token@ex.invalid/debian stable main\n",
                     DEB + "deb [bad http://deb.debian.org/debian bookworm main\n", DEB + "bad\x00text\n"):
            self.base.write_text(text)
            self.invoke("2\ny\n", 1)
            self.assertEqual(text, self.base.read_text())
            self.assertEqual("", self.log.read_text())
        self.assertEqual([], list(self.etc.rglob(".aicode*")))

    def test_symlinks_hardlinks_and_conflicts_are_not_overwritten(self):
        self.base.write_text(DEB)
        link = self.parts / "test.list"
        link.symlink_to(self.base)
        self.invoke("2\ny\n", 1)
        link.unlink()
        os.link(self.base, link)
        self.invoke("2\ny\n", 1)
        link.unlink()
        self.parts.rename(self.etc / "elsewhere")
        self.parts.symlink_to(self.etc / "elsewhere")
        self.invoke("2\ny\n", 1)
        self.parts.unlink()
        self.invoke("2\ny\n", 1, CONFLICT=str(self.base))
        self.assertEqual(DEB + "# external\n", self.base.read_text())
        self.assertEqual("", self.log.read_text())
        self.assertEqual([], list(self.etc.rglob(".aicode*")))

    def test_invalid_late_entry_and_failed_backup_block_every_write(self):
        self.base.write_text(DEB)
        late = self.parts / "added.list"
        self.invoke("2\ny\n", 1, NEW_FILE=str(late))
        self.assertEqual(DEB, self.base.read_text())
        self.assertEqual([], list(self.etc.rglob(".aicode*")))
        late.write_text(DEB.replace("bookworm", "bookworm-backports"))
        self.mocks += 'cp() { case "$*" in *added.list.undo) return 1 ;; esac; command cp "$@"; }\n'
        self.invoke("2\ny\n", 1)
        self.assertEqual(DEB, self.base.read_text())
        self.assertEqual("", self.log.read_text())

    def test_incomplete_staging_is_never_applied(self):
        self.base.write_text(DEB)
        self.mocks += '''
awk() {
    case "$*" in *mode=render*) printf 'deb ' ;; *) command awk "$@" ;; esac
}
'''
        self.invoke("2\ny\n", 1)
        self.assertEqual(DEB, self.base.read_text())
        self.assertEqual("", self.log.read_text())

    def test_after_update_conflict_preserves_external_edit_and_original_copy(self):
        self.base.write_text(DEB)
        self.mocks += 'mock_apt() { record apt-get "$@"; printf "# concurrent" > "$EXTERNAL"; }\n'
        out = self.invoke("2\ny\n", 1, EXTERNAL=str(self.base))
        self.assertIn("手动", out)
        self.assertEqual("# concurrent", self.base.read_text())
        self.assertEqual([DEB], [p.read_text() for p in self.backups(self.base)])

    def test_failed_update_restores_all_and_retains_private_backups(self):
        second = self.parts / "also.list"
        self.base.write_text(DEB)
        self.base.chmod(0o640)
        second.write_text(DEB.replace("bookworm", "bookworm-updates"))
        expected = [p.read_bytes() for p in (self.base, second)]
        out = self.invoke("5\ny\n", 1, UPDATE="1")
        self.assertIn("已恢复", out)
        self.assertNotIn("成功", out)
        for path, content in zip((self.base, second), expected):
            self.assertEqual(content, path.read_bytes())
            self.assertEqual([content], [backup.read_bytes() for backup in self.backups(path)])
        self.assertEqual(0o640, self.base.stat().st_mode & 0o777)
        self.assertEqual(0, next(self.etc.rglob(".aicode-mirror-*")).stat().st_mode & 0o077)

    def test_mid_commit_failure_and_failed_rollback_are_not_success(self):
        self.base.write_text(DEB)
        second = self.parts / "also.list"
        second.write_text(DEB.replace("bookworm", "bookworm-updates"))
        self.mocks += 'mv() { case "$*" in *also.list) return 7 ;; esac; command mv "$@"; }\n'
        self.invoke("6\ny\n", 1)
        self.assertEqual(DEB, self.base.read_text())
        self.assertEqual("", self.log.read_text())
        self.mocks += 'mv() { if [ -s "$LOG" ]; then return 8; fi; command mv "$@"; }\n'
        out = self.invoke("2\ny\n", 1, UPDATE="1")
        self.assertNotIn("已恢复", out)
        self.assertIn("手动", out)
        self.assertTrue(any(p.read_text() == DEB for p in self.backups(self.base)))


if __name__ == "__main__":
    unittest.main()
