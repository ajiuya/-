import os
import shlex
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app/src/main/assets/aicode/chroot/android.sh"
CLT = "https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip"
ARM = "https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip"
BUILD = "build-tools/35.0.0"
PLATFORM = "platforms/android-36"
ENV = '''
chroot_android_env
chroot_android_env
printf '%s\\n' "${ANDROID_HOME-}" "${ANDROID_SDK_ROOT-}" "${JAVA_HOME-}" "$PATH"
'''


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def snapshot(root):
    return {p.relative_to(root): os.readlink(p) if p.is_symlink() else p.read_bytes() if p.is_file() else None
            for p in root.rglob("*")}


class ChrootAndroidTest(unittest.TestCase):
    def executable(self, path, body):
        write(path, f"#!/bin/sh\nset -eu\nroot={shlex.quote(str(self.root))}\n" + body + "\n")
        path.chmod(0o755)

    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix=".android-test-", dir=ROOT)
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.home = self.root / "home"
        self.opt = self.root / "opt/android-sdk"
        self.sdk = self.home / "android/sdk"
        self.jdk = self.root / "existing jdk"
        self.bin = self.root / "bin"
        self.log = self.root / "events"
        self.log.touch()
        self.bin.mkdir()
        for name in ("mkdir", "mktemp", "mv", "chmod", "cp", "rm", "env", "readlink", "grep"):
            (self.bin / name).symlink_to(shutil.which(name, path="/bin:/usr/bin"))
        self.script = self.root / "android.sh"
        write(self.script, SCRIPT.read_text(encoding="utf-8").replace("/opt/android-sdk", "$TEST_ROOT/opt/android-sdk"))
        write(self.home / ".profile", "invalid $(exit 55)\n")
        write(self.home / ".gradle/gradle.properties", "keep=1\n")
        self.make_jdk(self.jdk)
        for name in ("java", "javac"):
            (self.bin / name).symlink_to(self.jdk / "bin" / name)
        self.executable(self.bin / "uname", 'printf "%s\\n" "${ARCH:-aarch64}"')
        self.mock_downloads()
        self.mock_sdk()

    def make_jdk(self, path):
        write(path / "release", 'JAVA_VERSION="17.0.18"\nOTHER=$(printf injected > "$TEST_ROOT/unexpected")\n')
        for name, output in [("java", 'openjdk version "17.0.18"'), ("javac", "javac 17.0.18")]:
            self.executable(path / "bin" / name, f'''
echo {name} >> "$root/events"
[ "$1" = -version ] && [ -z "${{JAVA_TOOL_OPTIONS-}}${{_JAVA_OPTIONS-}}" ] || exit 55
[ ! -f "$root/bad-{name}" ] || exit 9
if [ -f "$root/old-{name}" ]; then echo '{output.replace('17.', '11.')}' >&2; else echo '{output}' >&2; fi
''')

    def mock_downloads(self):
        self.executable(self.bin / "curl", r'''
[ "$1" = -q ] && [ -z "${CURL_HOME-}${HTTPS_PROXY-}" ] || exit 55
case " $* " in *' --proto =https --proto-redir =https -fL '*) ;; *) exit 55;; esac
proxy=
while [ "$#" -gt 0 ]; do
    case "$1" in -o) out=$2; shift;; --proxy) proxy=$2; shift;; https://*) url=$1;; esac
    shift
done
if [ -f "$root/proxy" ]; then
    read -r expected < "$root/proxy"
    [ "$proxy" = "$expected" ] || exit 55
    echo curl-proxy >> "$root/events"
else
    [ -z "$proxy" ] || exit 55
fi
printf '%s\n' "$url" >> "$root/events"
[ ! -f "$root/network-error" ] || exit 22
printf '%s\n' "$url" > "$out"
''')
        self.executable(self.bin / "wc", f'''
read -r url
[ "$1" = -c ] && [ "$url" = {CLT} ] || exit 55
if [ -f "$root/bad-size" ]; then echo 164760898; else echo 164760899; fi
''')
        for command, url, name, digest in [
            ("sha1sum", CLT, "clt", "5fdcc763663eefb86a5b8879697aa6088b041e70"),
            ("sha256sum", ARM, "arm", "db1cea2c4454d5f9c5a802646b2d1cf560b4ee7badbe23e51ab8e1881bb50fc2"),
        ]:
            self.executable(self.bin / command, f'''
read -r url
[ "$url" = {url} ] || exit 55
digest={digest}
[ ! -f "$root/bad-{name}" ] || digest=bad
printf '%s  -\\n' "$digest"
''')
        self.executable(self.bin / "unzip", f'''
[ "$1" = -q ] && [ "$3" = -d ] || exit 55
read -r url < "$2"
case "$url" in {CLT}) id=clt;; {ARM}) id=arm;; *) exit 55;; esac
echo "unzip-$id" >> "$root/events"
[ ! -f "$root/unzip-error" ] || exit 9
mkdir -p "$4"
cp -R "$root/$id/." "$4/"
''')

    def mock_sdk(self):
        clt = self.root / "clt/cmdline-tools"
        write(clt / "source.properties", "Pkg.Revision=19.0\n")
        self.executable(clt / "bin/sdkmanager", r'''
echo sdkmanager >> "$root/events"
jdk="$root/existing jdk"
if [ -f "$root/selected-jdk" ]; then read -r jdk < "$root/selected-jdk"; fi
[ "$ANDROID_HOME" = "$ANDROID_SDK_ROOT" ] && [ "$JAVA_HOME" = "$jdk" ] && [ "$PATH" = "$root/bin" ] || exit 55
[ -z "${BASH_ENV-}${JAVA_OPTS-}${JAVA_TOOL_OPTIONS-}${_JAVA_OPTIONS-}${SDKMANAGER_OPTS-}${SDK_TEST_BASE_URL-}" ] || exit 55
[ "$ANDROID_USER_HOME" = "$HOME/.android" ] && [ "$ANDROID_HOME" = "$HOME/sdk" ] && [ "$TMPDIR" = "$HOME" ] || exit 55
if [ -f "$root/proxy" ]; then
    read -r expected < "$root/proxy"
    case "$expected" in http://*) type=http;; socks5h://*) type=socks;; *) exit 55;; esac
    authority=${expected#*://}
    [ "$1" = "--proxy=$type" ] && [ "$2" = "--proxy_host=${authority%:*}" ] &&
        [ "$3" = "--proxy_port=${authority##*:}" ] || exit 55
    shift 3
    echo sdkmanager-proxy >> "$root/events"
fi
[ "$*" = "--sdk_root=$ANDROID_HOME --install platforms;android-36 build-tools;35.0.0 platform-tools" ] || exit 55
[ ! -f "$root/manager-error" ] || exit 9
read -r consent && [ "$consent" = manual-consent ] || exit 0
mkdir -p "$ANDROID_HOME/licenses"
echo accepted > "$ANDROID_HOME/licenses/android-sdk-license"
[ ! -f "$root/missing-payload" ] || exit 0
cp -R "$root/payload/." "$ANDROID_HOME/"
''')
        payload = self.root / "payload"
        write(payload / PLATFORM / "android.jar", "api 36")
        write(payload / PLATFORM / "source.properties", "AndroidVersion.ApiLevel=36\n")
        write(payload / BUILD / "source.properties", "Pkg.Revision=35.0.0\n")
        write(payload / "platform-tools/source.properties", "Pkg.Revision=35.0.2\n")
        for src, build, name in [(payload, BUILD, "x86"), (self.root / "arm", "build-tools", "arm")]:
            self.executable(src / "platform-tools/adb", "exit 0")
            self.executable(src / build / "aapt2", f'''
echo aapt2-{name} >> "$root/events"
[ "$1" = version ] && [ ! -f "$root/bad-aapt2" ] || exit 9
[ ! -f "$root/silent-aapt2" ] || exit 0
if [ -f "$root/race" ]; then
    mkdir -p "$root/home/android/sdk"
    echo user > "$root/home/android/sdk/keep"
fi
echo 'Android Asset Packaging Tool (aapt) 2.19'
''')

    def existing(self, sdk):
        shutil.copytree(self.root / "payload", sdk)
        shutil.copytree(self.root / "clt/cmdline-tools", sdk / "cmdline-tools/latest")

    def shell(self, action, expected=0, consent="manual-consent\n", **overrides):
        env = {"CHROOT_HOME": str(self.home), "HOME": str(self.root / "other"), "PATH": str(self.bin),
               "TEST_ROOT": str(self.root), "JAVA_OPTS": "invalid", "JAVA_TOOL_OPTIONS": "invalid",
               "_JAVA_OPTIONS": "invalid", "SDKMANAGER_OPTS": "invalid", "SDK_TEST_BASE_URL": "invalid",
               "CURL_HOME": "invalid", "BASH_ENV": "invalid", **overrides}
        harness = r'''
set -u
chroot_confirm() { printf 'CONFIRM: %s\n' "$1"; echo confirm >> "$TEST_ROOT/events"; return "${DENY:-0}"; }
chroot_install_packages() {
    echo "packages-$1" >> "$TEST_ROOT/events"
    if [ -f "$TEST_ROOT/selected-jdk" ]; then
        read -r wanted < "$TEST_ROOT/selected-jdk"
        [ "${JAVA_HOME-}" = "$wanted" ] && [ "$PATH" = "$TEST_ROOT/bin" ] || return 1
    fi
    if [ -d "$TEST_ROOT/jdk-bin" ]; then mv "$TEST_ROOT/jdk-bin/java" "$TEST_ROOT/jdk-bin/javac" "$PATH/"; fi
    return "${PACKAGES:-0}"
}
curl() { echo unexpected-function >> "$TEST_ROOT/events"; exit 55; }
. "$1"
'''
        result = subprocess.run(["/bin/sh", "-c", harness + action, "android-test", str(self.script)],
                                env=env, cwd=self.root, text=True, capture_output=True, input=consent, timeout=5)
        self.assertEqual(expected, result.returncode, result.stdout + result.stderr + self.log.read_text())
        return result.stdout + result.stderr

    def test_source_and_empty_env_are_silent_and_side_effect_free(self):
        before = snapshot(self.root)
        self.assertEqual("", self.shell(":"))
        self.assertEqual(["", "", "", str(self.bin)], self.shell(ENV).splitlines())
        self.assertIn("Android", self.shell("chroot_android_status"))
        self.assertEqual(before, snapshot(self.root))

    def test_existing_opt_and_explicit_sdk_are_discovered_without_execution(self):
        self.existing(self.opt)
        write(self.opt / PLATFORM / "source.properties", "Pkg.Revision=2\nAndroidVersion.ApiLevel=36\n")
        write(self.opt / "cmdline-tools/latest/source.properties", "Pkg.Revision=22.0\n")
        write(self.opt / "platform-tools/source.properties", "Pkg.Revision=37.0.3\n")
        selected = self.root / "my sdk"
        java = self.root / "chosen jdk"
        self.make_jdk(java)
        self.existing(selected)
        before = snapshot(self.root)
        for sdk, jdk, settings in [(self.opt, self.jdk, {}), (selected, java, {"ANDROID_HOME": str(selected), "JAVA_HOME": str(java)}),
                                   (selected, self.jdk, {"ANDROID_SDK_ROOT": str(selected)})]:
            home, sdk_root, java_home, path = self.shell(ENV, **settings).splitlines()
            self.assertEqual((str(sdk), str(sdk), str(jdk)), (home, sdk_root, java_home))
            for entry in (jdk / "bin", sdk / "cmdline-tools/latest/bin", sdk / BUILD, sdk / "platform-tools", self.bin):
                self.assertEqual(1, path.split(":").count(str(entry)))
            self.assertIn(str(sdk), self.shell("chroot_android_status", **settings))
        self.assertEqual(before, snapshot(self.root))

    def test_readonly_user_paths_are_data_and_never_reassigned(self):
        sdk = self.root / 'sdk $(printf 1 > unexpected)'
        self.existing(sdk)
        before = snapshot(self.root)
        result = self.shell("readonly JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT\n" + ENV, JAVA_HOME=str(self.jdk),
                            ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk))
        self.assertEqual([str(sdk), str(sdk), str(self.jdk)], result.splitlines()[:3])
        self.assertEqual(before, snapshot(self.root))

    def test_conflicts_and_incomplete_metadata_are_never_repaired(self):
        self.existing(self.sdk)
        self.existing(self.opt)
        for settings in ({}, {"ANDROID_HOME": str(self.opt), "ANDROID_SDK_ROOT": str(self.sdk)},
                         {"ANDROID_HOME": "$(printf injected > unexpected)"}, {"ANDROID_HOME": str(self.root / "missing")},
                         {"ANDROID_HOME": str(self.sdk), "JAVA_HOME": str(self.root / "missing")}):
            before = snapshot(self.root)
            self.assertTrue(self.shell("chroot_android_install", 1, **settings).strip())
            self.assertEqual(str(self.bin), self.shell(ENV, **settings).splitlines()[-1])
            self.assertEqual(before, snapshot(self.root))
        for path, bad in [(self.sdk / PLATFORM / "source.properties", "AndroidVersion.ApiLevel=35"),
                          (self.sdk / BUILD / "source.properties", "Pkg.Revision=35.0.1"),
                          (self.sdk / BUILD / "source.properties", "Pkg.Revision=35.0.0\nPkg.Revision=35.0.1\n"),
                          (self.sdk / "cmdline-tools/latest/source.properties", ""),
                          (self.sdk / "platform-tools/source.properties", ""),
                          (self.sdk / PLATFORM / "android.jar", ""), (self.jdk / "release", 'JAVA_VERSION="11"')]:
            original = path.read_text()
            write(path, bad)
            before = snapshot(self.root)
            self.shell("chroot_android_install", 1, ANDROID_HOME=str(self.sdk))
            self.assertEqual(str(self.bin), self.shell(ENV, ANDROID_HOME=str(self.sdk)).splitlines()[-1])
            self.assertEqual(before, snapshot(self.root))
            write(path, original)

    def test_symlinked_parent_and_dangling_target_are_not_written(self):
        self.opt.parent.mkdir()
        for path in (self.home / "android", self.opt):
            path.symlink_to(self.root if path != self.opt else self.root / "absent")
            before = snapshot(self.root)
            self.shell("chroot_android_install", 1)
            self.assertEqual(before, snapshot(self.root))
            path.unlink()

    def test_decline_before_packages_network_and_writes(self):
        before = snapshot(self.home)
        result = self.shell("chroot_android_install", 2, DENY="3")
        plan = result.split("CONFIRM:")[0]
        for item in [CLT, ARM, "Android SDK 许可", "第三方许可", "36", "35.0.0", str(self.sdk)]:
            self.assertIn(item, plan)
        self.assertEqual(["confirm"], self.log.read_text().splitlines())
        self.assertEqual(before, snapshot(self.home))
        for status in (1, 2):
            self.shell("chroot_android_install", status, PACKAGES=str(status))
            self.assertEqual(before, snapshot(self.home))
        self.assertNotIn("https:", self.log.read_text())

    def test_arm64_install_and_existing_validation(self):
        self.shell("chroot_android_install")
        self.assertEqual(["confirm", "packages-android", "java", "javac", CLT, "unzip-clt", "sdkmanager",
                          ARM, "unzip-arm", "aapt2-arm"], self.log.read_text().splitlines())
        self.assertEqual(str(self.sdk), self.shell(ENV).splitlines()[0])
        self.assertEqual("keep=1\n", (self.home / ".gradle/gradle.properties").read_text())
        self.assertEqual("invalid $(exit 55)\n", (self.home / ".profile").read_text())
        self.assertEqual([self.sdk], list(self.sdk.parent.iterdir()))
        before = snapshot(self.home)
        self.shell("chroot_android_install")
        (self.root / "bad-aapt2").touch()
        self.assertIn("aapt2", self.shell("chroot_android_install", 1))
        self.assertEqual(1, self.log.read_text().count(CLT))
        self.assertEqual(before, snapshot(self.home))

    def assert_proxy(self, endpoint, **variables):
        write(self.root / "proxy", endpoint + "\n")
        bypass = "localhost,127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,::1"
        output = self.shell("chroot_android_install", NO_PROXY=bypass, no_proxy=bypass, **variables)
        self.assertNotIn(endpoint, output)
        self.assertEqual(2, self.log.read_text().count("curl-proxy"))
        self.assertEqual(1, self.log.read_text().count("sdkmanager-proxy"))

    def test_http_proxy_applies_to_both_archives_and_sdkmanager(self):
        endpoint = "http://proxy.example:3128"
        self.assert_proxy(endpoint, **{key: endpoint for key in (
            "HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy")})

    def test_socks5h_proxy_applies_to_both_archives_and_sdkmanager(self):
        endpoint = "socks5h://127.0.0.1:1080"
        self.assert_proxy(endpoint, ALL_PROXY=endpoint, all_proxy=endpoint)

    def test_proxy_conflicts_or_unsupported_settings_stop_before_install(self):
        for settings in ({"HTTPS_PROXY": "invalid"}, {"http_proxy": "https://proxy.example:3128"},
                         {"all_proxy": "socks5h://test%20user:placeholder@proxy.example:1080"},
                         {"HTTPS_PROXY": "http://proxy.example:3128", "https_proxy": "http://proxy.example:3129"},
                         {"HTTP_PROXY": "http://proxy.example:3128", "ALL_PROXY": "socks5h://proxy.example:1080"},
                         {"ALL_PROXY": "http://proxy.example:65536"}, {"https_proxy": "http://bad:0"},
                         {"HTTPS_PROXY": "http://$(printf injected > unexpected):8080"},
                         {"HTTPS_PROXY": "http://proxy.example:3128", "NO_PROXY": "*"}):
            with self.subTest(keys=list(settings)):
                before = snapshot(self.root)
                output = self.shell("chroot_android_install", 1, **settings)
                self.assertIn("代理", output)
                for value in [*settings.values(), "placeholder", "proxy.example"]:
                    self.assertNotIn(value, output)
                self.assertEqual(before, snapshot(self.root))

    def test_original_tool_path_selects_user_jdk_without_changing_internal_path(self):
        user = self.root / "user jdk"
        self.make_jdk(user)
        for name in ("curl", "unzip", "env", "readlink", "awk", "sed"):
            self.executable(user / "bin" / name, 'echo unexpected-tool >> "$root/events"; exit 55')
        write(self.root / "selected-jdk", str(user) + "\n")
        settings = {"CHROOT_TOOL_PATH": f"{user / 'bin'}:{self.bin}"}
        self.shell("chroot_android_install", **settings)
        self.assertEqual(str(user), self.shell(ENV, **settings).splitlines()[2])
        self.assertIn(str(user), self.shell("chroot_android_status", **settings))
        self.assertNotIn("unexpected-tool", self.log.read_text())

    def test_explicit_java_home_precedes_original_tool_path(self):
        other = self.root / "other jdk"
        self.make_jdk(other)
        write(self.root / "selected-jdk", str(self.jdk) + "\n")
        self.shell("chroot_android_install", JAVA_HOME=str(self.jdk), CHROOT_TOOL_PATH=str(other / "bin"))

    def test_absent_jdk_discovered_after_package_step(self):
        staged = self.root / "jdk-bin"
        staged.mkdir()
        for name in ("java", "javac"):
            (self.bin / name).rename(staged / name)
        self.shell("chroot_android_install")
        self.assertEqual(str(self.jdk), self.shell(ENV).splitlines()[2])

    def test_x86_64_never_downloads_community_tools(self):
        self.shell("chroot_android_install", ARCH="x86_64")
        self.assertNotIn(ARM, self.log.read_text())
        self.assertIn("aapt2-x86", self.log.read_text())

    def test_failed_install_never_publishes_or_reuses_partial_data(self):
        for stage in ("network-error", "bad-clt", "bad-size", "unzip-error", "manager-error", "missing-payload",
                      "bad-arm", "bad-aapt2", "silent-aapt2"):
            with self.subTest(stage=stage):
                self.log.write_text("")
                flag = self.root / stage
                flag.touch()
                result = self.shell("chroot_android_install", 1)
                flag.unlink()
                self.assertFalse(self.sdk.exists())
                self.assertEqual([], list(self.sdk.parent.glob("*")))
                if stage in ("bad-clt", "bad-arm", "bad-size"):
                    self.assertIn("校验失败", result)
                    self.assertNotIn("unzip-arm" if stage == "bad-arm" else "unzip-clt", self.log.read_text())
        self.shell("chroot_android_install", 2, consent="n\n")
        self.assertFalse(self.sdk.exists())

    def test_hangup_during_cancel_cleanup_does_not_leave_a_staged_sdk(self):
        (self.bin / "rm").rename(self.root / "rm")
        self.executable(self.bin / "rm", r'''
[ "$PWD" = "$root/home/android" ] && [ "$#" = 2 ] && [ "$1" = -rf ] || exit 55
case "$2" in ./.sdk.??????) ;; *) exit 55;; esac
kill -HUP "$$"
exec "$root/rm" "$@"
''')
        self.shell("chroot_android_install", 2, consent="n\n")
        self.assertIn("sdkmanager", self.log.read_text())
        self.assertEqual([], list(self.sdk.parent.iterdir()))

    def test_incomplete_arm_archive_cannot_fall_back_to_x86(self):
        for relative in ("build-tools/aapt2", "platform-tools/adb"):
            tool = self.root / "arm" / relative
            saved = tool.rename(self.root / "saved")
            self.shell("chroot_android_install", 1)
            self.assertFalse(self.sdk.exists())
            self.assertNotIn("aapt2-x86", self.log.read_text())
            saved.rename(tool)

    def test_missing_checksum_tools_do_not_allow_extraction(self):
        for name in ("wc", "sha1sum", "sha256sum"):
            self.log.write_text("")
            saved = (self.bin / name).rename(self.root / name)
            self.shell("chroot_android_install", 1)
            self.assertNotIn("unzip-arm" if name == "sha256sum" else "unzip-clt", self.log.read_text())
            self.assertFalse(self.sdk.exists())
            saved.rename(self.bin / name)

    def test_unusable_or_old_jdk_stops_before_network(self):
        for failure in ("bad-java", "bad-javac", "old-java", "old-javac"):
            marker = self.root / failure
            marker.touch()
            self.assertIn("JDK", self.shell("chroot_android_install", 1))
            self.assertNotIn(CLT, self.log.read_text())
            self.assertFalse(self.sdk.exists())
            marker.unlink()

    def test_concurrent_target_is_preserved(self):
        (self.root / "race").touch()
        self.shell("chroot_android_install", 1)
        self.assertEqual({Path("keep"): b"user\n"}, snapshot(self.sdk))


if __name__ == "__main__":
    unittest.main()
