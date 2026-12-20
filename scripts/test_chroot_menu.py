import os
from pathlib import Path
import pty
import select
import signal
import shutil
import subprocess
import tempfile
import time
import unittest


ASSETS = Path(__file__).resolve().parents[1] / 'app/src/main/assets/aicode'
SCENARIOS = 'common base node python java go rust php'.split()


class ChrootMenuTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix='.menu-test-', dir=ASSETS.parents[4])
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.bin = self.root / 'tools'
        self.bin.mkdir()
        self.ready = self.root / '.ajiu-environment-ready'
        self.log = self.root / 'requests'
        self.log.touch()
        for name in 'awk grep head mkdir rmdir readlink flock'.split():
            (self.bin / name).symlink_to(shutil.which(name))
        self.shell = self.tool("custom shell's name", 'printf "SHELL:%s\\n" "$1"')
        self.entry = self.root / 'aicode'
        parts = [(ASSETS / f'lib/scenarios/{key}.sh').read_text() for key in SCENARIOS]
        parts += [(ASSETS / f'chroot/{name}.sh').read_text().replace('/opt/android-sdk', str(self.root / 'opt/sdk'))
                  for name in ('android', 'mirrors')]
        menu = (ASSETS / 'chroot/menu.sh').read_text()
        self.assertIn('CHROOT_HOME=/root', menu)
        self.assertIn('PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin', menu)
        for location in ('/etc/', '/usr/lib/os-release', '/lib/apk/', '/var/lib/dpkg/'):
            menu = menu.replace(location, str(self.root) + location)
        parts.append(menu.replace('CHROOT_HOME=/root', f'CHROOT_HOME={self.root}')
                     .replace('PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin', f'PATH={self.bin}'))
        self.entry.write_text('#!/bin/sh\n' + '\n'.join(parts))
        self.env = dict(PATH=str(self.bin), HOME=str(self.root), REQUESTS=str(self.log), TOOLS=str(self.bin))

    def tool(self, name, body='exit 0'):
        program = self.bin / name
        program.write_text('#!/bin/sh\n' + body + '\n')
        program.chmod(0o755)
        return program

    def package_manager(self, command='apk'):
        def fixture(name, text):
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text)
        fixture('etc/os-release', 'ID=alpine\n' if command == 'apk' else 'ID=debian\n')
        fixture('lib/apk/db/installed', 'P:base\n')
        fixture('etc/apk/world', 'base\n')
        fixture('etc/apk/repositories', 'file:///repo\n')
        fixture('etc/apt/sources.list', 'deb file:///repo stable main\n')
        fixture('var/lib/dpkg/status', 'Package: base\n')
        self.tool('dpkg', '''case "$1" in
            --print-architecture) printf '%s' "${ARCH:-arm64}" ;;
            --audit) printf '%s' "${AUDIT:-}" ;;
            --configure) printf '%s\\n' "$*" >> "$REQUESTS" ;;
            *) exit 90 ;; esac''')
        self.tool(command, '''if [ "$1" = --print-arch ]; then printf '%s' "${ARCH:-aarch64}"; exit 0; fi
printf '%s\\n' "$*" >> "$REQUESTS"
case " $* " in
    *' update '*) exit "${FAIL_UPDATE:-0}" ;;
    *' search '*) printf '%s-1.0-r0\\n' "$3"; exit 0 ;;
    *' install '*|*' add '*) ;;
    *) exit 89 ;;
esac
[ -z "$FAIL_INSTALL" ] || exit "$FAIL_INSTALL"
[ -z "$MISSING_AFTER_INSTALL" ] || exit 0
for p in "$@"; do
    case "$p" in
        install|add|-*) continue ;;
        ripgrep) p=rg ;;
        nodejs) p=node ;;
        py3-pip|python3-pip) p=pip3 ;;
        golang-go) p=go ;;
        rust) p=rustc ;;
        php-cli|php8*) p=php ;;
        openjdk*) p='java javac' ;;
    esac
    for cmd in $p; do
        case "$cmd" in java) label='openjdk version' ;; *) label=$cmd ;; esac
        printf '#!/bin/sh\\nprintf "%s 21.0.1\\\\n"\\n' "$label" > "$TOOLS/$cmd"
        /bin/chmod +x "$TOOLS/$cmd"
    done
done''')

    def start(self, first=True):
        master, slave = pty.openpty()
        self.addCleanup(os.close, master)
        args = ['/bin/sh', self.entry] + (['--first-run', self.shell] if first else [])
        with os.fdopen(slave, 'rb') as tty:
            proc = subprocess.Popen(args, env=self.env, cwd=self.root, stdin=tty, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.wait, 3)
        self.addCleanup(proc.kill)
        return proc, master

    def interact(self, data, first=True):
        proc, master = self.start(first)
        os.write(master, data.encode() + b'\x04')
        output = proc.communicate(timeout=5)[0]
        if first:
            self.assertEqual(0, proc.returncode, output)
            self.assertIn('SHELL:-i', output)
        return output

    def gradle_project(self):
        self.project = self.root / 'project dir'
        self.project.mkdir()
        return self.tool('gradlew', r'''printf '%s\0' "$#" "$@" >> "$REQUESTS"
case "$1" in fail) exit 37 ;; esac''').rename(self.project / 'gradlew')

    def gradle(self, *args, keys=None):
        self.log.write_text('')
        command = ['/bin/sh', self.entry, 'gradle', *args]
        options = dict(cwd=self.project, env=self.env, capture_output=True, text=True, timeout=5)
        if keys is None:
            return subprocess.run(command, input='r\nq\n', **options)
        master, slave = pty.openpty()
        with os.fdopen(master, 'wb', buffering=0) as keyboard, os.fdopen(slave, 'rb') as tty:
            keyboard.write(keys)
            return subprocess.run(command, stdin=tty, **options)

    def assert_gradle_calls(self, *groups):
        expected = ''.join('\0'.join([str(len(group)), *group, '']) for group in groups)
        self.assertEqual(expected.encode(), self.log.read_bytes())

    def test_gradle_preserves_grouped_argv_and_reports_status_on_stderr(self):
        self.gradle_project()
        (self.project / 'SampleTest').touch()
        first = ['test', '--profile', '--tests', '*Test', '-Pname=two words']
        second = ['assembleDebug', '$( : > injected )', 'a\nb', "'quoted'", '"$HOME"', '', 'a;b|c&d']
        result = self.gradle(*first, '--next', *second)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((self.project / 'injected').exists())
        self.assert_gradle_calls(first, second)
        self.assertNotIn('[gradle ', result.stdout)
        for index in (1, 2):
            self.assertRegex(result.stderr, rf'(?m)^\[gradle {index}\](?=.*\bexit=0\b).*\d+\s*(?:ms|s|秒)')

    def test_gradle_rejects_invalid_groups_before_running(self):
        self.gradle_project()
        for args in [(), ('--warm',), ('--next', 'test'), ('test', '--next'), ('test', '--next', '--next', 'build'),
                     ('test', '--warm'), ('test', '--next', '--warm', 'build'), ('--warm', '--warm', 'test')]:
            with self.subTest(args=args):
                result = self.gradle(*args, keys=b'q\n\x04')
                self.assertNotEqual(0, result.returncode, result.stderr)
                self.assert_gradle_calls()

    def test_gradle_requires_executable_wrapper_in_current_directory(self):
        wrapper = self.gradle_project()
        fallback = self.tool('gradle', 'echo fallback >> "$REQUESTS"')
        (self.bin / 'gradlew').symlink_to(fallback)
        (self.root / 'gradlew').symlink_to(fallback)
        wrapper.chmod(0o644)
        for missing in (False, True):
            with self.subTest(missing=missing):
                if missing:
                    wrapper.unlink()
                result = self.gradle('test')
                self.assertNotEqual(0, result.returncode, result.stderr)
                self.assert_gradle_calls()

    def test_gradle_stops_at_first_failure_and_returns_wrapper_status(self):
        self.gradle_project()
        for prefix, keys in [((), None), (('--warm',), b'r\nq\n\x04')]:
            with self.subTest(prefix=prefix):
                result = self.gradle(*prefix, 'check', '--next', 'fail', '--next', 'build', keys=keys)
                self.assertEqual(37, result.returncode, result.stderr)
                self.assertRegex(result.stderr, r'(?m)^\[gradle 2\].*\bexit=37\b')
                self.assert_gradle_calls(['check'], ['fail'])

    def test_gradle_warm_requires_tty_and_replays_only_on_exact_r(self):
        self.gradle_project()
        first, second = ['test', '--tests', '*Test'], ['build', '-Pname=a b', 'a\nb', '$HOME']
        args = ['--warm', *first, '--next', *second]
        self.assertNotEqual(0, self.gradle(*args).returncode)
        self.assert_gradle_calls()
        for keys, runs in [(b'r\nr\nq\nr\n', 3), (b'R\nr\n', 1), (b' r \nr\n', 1), (b'\nr\n', 1), (b'', 1)]:
            with self.subTest(keys=keys):
                result = self.gradle(*args, keys=keys + b'\x04')
                self.assertEqual(0, result.returncode, result.stderr)
                self.assert_gradle_calls(*([first, second] * runs))

    def test_gradle_warm_stops_after_idle_timeout(self):
        self.gradle_project()
        entry = self.entry.read_text()
        self.assertEqual(1, entry.count('read -r -t 300'))
        self.entry.write_text(entry.replace('read -r -t 300', 'read -r -t 1'))
        start = time.monotonic()
        result = self.gradle('--warm', 'check', keys=b'')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertGreaterEqual(time.monotonic() - start, 0.8)
        self.assert_gradle_calls(['check'])

    def test_ubuntu_deb822_and_interrupted_configuration(self):
        self.package_manager('apt-get')
        (self.root / 'etc/os-release').write_text('ID="ubuntu"\n')
        (self.root / 'etc/apt/sources.list').unlink()
        sources = self.root / 'etc/apt/sources.list.d/ubuntu.sources'
        sources.parent.mkdir()
        sources.write_text('Types: deb\nURIs: file:///repo\nSuites: noble\nEnabled: no\n')
        self.assertIn('deb822', self.interact('1\ny\n'))
        sources.write_text('Types: deb\nURIs: file:///repo\nSuites: noble\n')
        self.env['AUDIT'] = 'pending'
        self.assertIn('未完成的配置', self.interact('1\ny\n'))
        self.interact('2\nr\nn\n0\n')
        self.assertEqual('', self.log.read_text())
        self.interact('2\nr\ny\n0\n')
        self.assertEqual('--configure -a\n', self.log.read_text())
        self.assertFalse(self.ready.exists())
        self.env.pop('AUDIT')
        self.interact('1\ny\n')
        self.assertTrue(self.ready.exists())

    def test_alpine_missing_database_or_wrong_arch_is_not_repaired(self):
        self.package_manager()
        self.env['ARCH'] = 'x86_64'
        self.assertIn('aarch64', self.interact('1\ny\n'))
        self.env.pop('ARCH')
        (self.root / 'lib/apk/db/installed').unlink()
        self.assertIn('数据库', self.interact('1\ny\n'))
        self.assertEqual('', self.log.read_text())
        self.assertFalse(self.ready.exists())

    def test_exit_view_cancel_and_eof_remain_retryable(self):
        self.package_manager()
        for answer in ('4\n', '3\nn\n', '1\nn\n', '2\n0\n', '2\ns\n0\n', '2\nm\n0\n0\n', ''):
            with self.subTest(answer=answer):
                output = self.interact(answer)
                self.assertIn('自动安装依赖', output)
                self.assertFalse(self.ready.exists(), output)
                self.assertEqual('', self.log.read_text())
        self.interact('3\ny\n')
        self.assertTrue(self.ready.is_dir())
        self.assertEqual('SHELL:-i\n', self.interact(''))
        self.assertIn('环境安装', self.interact('0\n', first=False))
        self.assertEqual('', self.log.read_text())

    def test_existing_tools_are_preserved_and_success_is_instance_local(self):
        self.package_manager()
        original = self.tool('git', 'exit 0 # previous').read_bytes()
        self.tool('node')
        output = self.interact('1\ny\n')
        self.assertTrue(self.ready.exists(), output)
        self.assertEqual(original, (self.bin / 'git').read_bytes())
        requests = self.log.read_text().splitlines()
        self.assertEqual(2, len(requests))
        self.assertIn('update', requests[0])
        self.assertEqual({'bash', 'curl', 'ripgrep', 'npm', 'python3', 'py3-pip'},
                         {s for s in requests[1].split()[1:] if not s.startswith('-')})
        self.log.write_text('')
        self.assertIn('已有', self.interact('1\ny\n', first=False))
        self.assertEqual('', self.log.read_text())
        self.assertFalse((self.root / '.provisioned').exists())

    def test_user_path_tools_are_kept_but_the_package_manager_uses_the_system_path(self):
        self.package_manager()
        user = self.root / 'user tools'
        user.mkdir()
        self.env['PATH'] = f'{user}:{self.bin}'
        for cmd in ('node', 'npm'):
            self.tool(cmd, 'printf "%s\\n" "$0" >> "$HOME/verified"').rename(user / cmd)
        self.tool('apk-in-path', 'exit 81').rename(user / 'apk')
        self.assertIn('已找到 node', self.interact('s\n0\n', first=False))
        self.assertFalse((self.root / 'verified').exists())
        self.assertEqual('', self.log.read_text())
        output = self.interact('2\n3\ny\n')
        self.assertTrue(self.ready.is_dir(), output)
        update, install = self.log.read_text().splitlines()
        self.assertEqual('update', update)
        self.assertNotIn('nodejs', install)
        self.assertNotIn('npm', install)
        self.assertEqual({'node', 'npm'}, {Path(p).name for p in (self.root / 'verified').read_text().splitlines()})

    def test_broken_explicit_java_home_never_requests_system_packages(self):
        self.package_manager()
        self.env['JAVA_HOME'] = str(self.root / 'jre')
        for answer in ('5', 'c\n3:17'):
            with self.subTest(answer=answer):
                if answer == '5':
                    java = self.root / 'jre/bin/java'
                    java.parent.mkdir(parents=True)
                    self.tool('java').rename(java)
                else:
                    self.env['JAVA_HOME'] = str(self.root / 'unavailable')
                output = self.interact(f'2\n{answer}\ny\n')
                self.assertIn('JAVA_HOME', output)
                self.assertFalse(self.ready.exists())
                self.assertEqual('', self.log.read_text())

    def test_android_choice_reuses_the_selected_jdk_and_exports_sdk_to_the_original_shell(self):
        self.package_manager()
        (self.bin / 'env').symlink_to(shutil.which('env'))
        for cmd in ('bash', 'curl', 'rg', 'git', 'unzip'):
            self.tool(cmd)
        jdk = self.root / 'user jdk'
        (jdk / 'bin').mkdir(parents=True)
        (jdk / 'release').write_text('JAVA_VERSION="21.0.1"\n')
        self.tool('java', '''printf 'openjdk version "21.0.1"\\n' ''').rename(jdk / 'bin/java')
        self.tool('javac', 'printf "javac 21.0.1\\n"').rename(jdk / 'bin/javac')
        self.env['PATH'] = f'{jdk}/bin:{self.bin}'
        sdk = self.root / 'android/sdk'
        for folder, tool, revision in [('cmdline-tools/latest', 'bin/sdkmanager', '19.0'),
                                       ('platform-tools', 'adb', '35.0.2'), ('build-tools/35.0.0', 'aapt2', '35.0.0')]:
            dest = sdk / folder / tool
            dest.parent.mkdir(parents=True)
            self.tool(dest.name, 'printf "tool version\\n"').rename(dest)
            (sdk / folder / 'source.properties').write_text(f'Pkg.Revision={revision}\n')
        platform = sdk / 'platforms/android-36'
        platform.mkdir(parents=True)
        (platform / 'source.properties').write_text('AndroidVersion.ApiLevel=36\n')
        (platform / 'android.jar').write_bytes(b'api36')
        self.tool(self.shell.name, 'printf "SHELL:%s\\n%s\\n%s\\n%s\\n" "$1" "$JAVA_HOME" "$ANDROID_HOME" "$ANDROID_SDK_ROOT"')
        self.interact('2\n9\ny\nn\n')
        self.assertFalse(self.ready.exists())
        output = self.interact('2\n9\ny\ny\n')
        self.assertTrue(self.ready.is_dir(), output)
        self.assertIn('已验证', output)
        self.assertEqual(f'SHELL:-i\n{jdk}\n{sdk}\n{sdk}\n', self.interact(''))
        self.assertEqual('', self.log.read_text())

    def test_apt_plans_only_missing_runtime_and_custom_choice(self):
        self.package_manager('apt-get')
        for cmd in ('bash', 'curl', 'rg', 'git', 'python3'):
            self.tool(cmd)
        output = self.interact('2\nc\n2 4\ny\n')
        self.assertTrue(self.ready.is_dir(), output)
        self.assertIn('python3-pip', self.log.read_text())
        self.assertIn('golang-go', self.log.read_text())
        self.assertNotIn('nodejs', self.log.read_text())
        self.assertNotIn('python3 ', self.log.read_text())

    def test_unknown_package_manager_and_invalid_choice_never_install(self):
        self.interact('1\ny\n')
        self.assertFalse(self.ready.exists())
        self.package_manager()
        self.interact('2\nc\n1 ; touch injected\n')
        self.assertFalse((self.root / 'injected').exists())
        self.assertFalse(self.ready.exists())
        self.assertEqual('', self.log.read_text())

    def test_failed_update_install_or_verification_never_marks_complete(self):
        self.package_manager()
        for variable in ('FAIL_UPDATE', 'FAIL_INSTALL', 'MISSING_AFTER_INSTALL'):
            self.env[variable] = '9'
            output = self.interact('1\ny\n')
            self.assertIn('失败', output)
            self.assertFalse(self.ready.exists())
            if variable == 'FAIL_UPDATE':
                self.assertEqual(['update'], self.log.read_text().splitlines())
            del self.env[variable]
        self.interact('1\ny\n')
        self.assertTrue(self.ready.exists())

    def test_other_tab_still_gets_a_shell_and_lock_recovers_after_kill(self):
        proc, _ = self.start()
        self.assertTrue(select.select([proc.stdout], [], [], 3)[0])
        self.assertNotIn('自动安装依赖', self.interact('3\ny\n'))
        self.assertFalse(self.ready.exists())
        proc.kill()
        proc.communicate(timeout=3)
        self.assertIn('自动安装依赖', self.interact('3\ny\n'))
        self.assertTrue(self.ready.is_dir())

    def test_scenario_package_mapping_and_version_choice(self):
        self.package_manager()
        for key, packages in [('c\n3:21', ('openjdk21-jdk',)), ('7', ('rust', 'cargo')),
                              ('8', ('php', 'composer')), ('3', ('nodejs', 'npm')), ('4', ('python3', 'py3-pip'))]:
            with self.subTest(key=key):
                self.log.write_text('')
                output = self.interact(f'{key}\ny\n', first=False)
                self.assertIn('已完成环境选择', output)
                for package in packages:
                    self.assertIn(package, self.log.read_text().split())
        self.log.write_text('')
        self.assertIn('未替换', self.interact('c\n3:17\ny\n', first=False))
        self.assertEqual('', self.log.read_text())

    def test_apt_java_uses_only_available_jdk_after_confirmed_refresh(self):
        self.package_manager('apt-get')
        self.tool('apt-cache', '''printf '%s\\n' "$*" >> "$REQUESTS"
case "$2" in openjdk-21-*) printf '  Candidate: 21.0.1\\n' ;; esac''')
        self.interact('2\n5\nn\n')
        self.assertEqual('', self.log.read_text())
        output = self.interact('2\n5\ny\n')
        self.assertTrue(self.ready.is_dir(), output)
        update, policy, install = self.log.read_text().splitlines()
        self.assertIn('update', update)
        self.assertIn('openjdk-21-jdk-headless', policy)
        self.assertIn('openjdk-21-jdk-headless', install)
        self.assertNotIn('openjdk21-jdk', install)

    def test_interrupted_prompt_returns_to_shell_without_marking_complete(self):
        proc, _ = self.start()
        self.assertTrue(select.select([proc.stdout], [], [], 3)[0])
        proc.send_signal(signal.SIGINT)
        output = proc.communicate(timeout=3)[0]
        self.assertIn('SHELL:-i', output)
        self.assertFalse(self.ready.exists())
        self.assertIn('自动安装依赖', self.interact('4\n'))

    def test_instance_replacement_cannot_inherit_completion_from_another_home(self):
        self.interact('3\ny\n')
        other = self.root / 'other'
        other.mkdir()
        self.entry.write_text(self.entry.read_text().replace(f'CHROOT_HOME={self.root}', f'CHROOT_HOME={other}'))
        self.assertIn('自动安装依赖', self.interact('4\n'))
        self.assertTrue(self.ready.exists())
        self.assertFalse((other / self.ready.name).exists())

    def test_missing_lock_never_installs_and_unusable_marker_does_not_hide_an_error(self):
        self.package_manager()
        (self.bin / 'flock').rename(self.bin / 'no-flock')
        self.assertIn('flock', self.interact('1\ny\n'))
        self.assertEqual('', self.log.read_text())
        (self.bin / 'no-flock').rename(self.bin / 'flock')
        self.ready.write_text('user')
        self.assertIn('无法记录', self.interact('3\ny\n'))
        self.assertEqual('user', self.ready.read_text())
        self.assertIn('自动安装依赖', self.interact('4\n'))

    def test_manual_entry_skips_first_run_and_cannot_consume_piped_choices(self):
        self.package_manager()
        result = subprocess.run(['/bin/sh', self.entry], input='1\ny\n', cwd=self.root, env=self.env,
                                text=True, capture_output=True, timeout=5)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('', self.log.read_text())
        output = self.interact('m\n0\ns\n0\n', first=False)
        self.assertIn('网络与换源', output)
        self.assertIn('Android', output)
        self.assertNotIn('首次环境准备', output)
        self.assertFalse(self.ready.exists())
        self.assertIn('已完成环境选择', self.interact('2\ny\n', first=False))
        self.assertEqual('SHELL:-i\n', self.interact(''))

    def test_non_tty_never_reads_a_choice(self):
        self.package_manager()
        result = subprocess.run(['/bin/sh', self.entry, '--first-run', self.shell], input='1\ny\n',
                                cwd=self.root, env=self.env, text=True, capture_output=True, timeout=5)
        self.assertEqual('SHELL:-i\n', result.stdout)
        self.assertEqual('', self.log.read_text())
        self.assertFalse(self.ready.exists())


if __name__ == '__main__':
    unittest.main()
