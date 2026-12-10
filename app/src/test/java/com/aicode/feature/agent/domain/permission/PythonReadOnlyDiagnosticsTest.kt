package com.aicode.feature.agent.domain.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PythonReadOnlyDiagnosticsTest {
    @Test fun readsCompleteProcessAndGuestDiagnostics() {
        for (body in listOf(
            PythonReadOnlyDiagnosticFixtures.procScanBody,
            PythonReadOnlyDiagnosticFixtures.fixedPidBody,
            PythonReadOnlyDiagnosticFixtures.guestDirectoryBody
        )) assertNotNull(body, PythonReadOnlyDiagnostics.readPaths(body))
    }

    @Test fun supportsReadOnlyDataProcessingWithoutResolvingDynamicPaths() {
        val body = """
            from pathlib import Path
            import os
            for p in Path('/proc').iterdir():
                if not p.name.isdigit():continue
                try:
                    a = (p/'cmdline').read_bytes().split(b'\0')
                    args = [x.decode(errors='replace') for x in a if x]
                    if not any('GradleDaemon' in x for x in args):continue
                    st = (p/'status').read_text().splitlines()
                    s = (p/'stat').read_text().rsplit(')',1)[1].split()
                    print(p.name, ' '.join(x for x in st if x.startswith('State:')), round((int(s[11])+int(s[12]))/os.sysconf('SC_CLK_TCK'),1))
                except (OSError, ValueError, IndexError):
                    pass
        """.trimIndent()
        assertEquals(setOf("/proc"), PythonReadOnlyDiagnostics.readPaths(body))
    }

    @Test fun tracksReadPathsThroughNestedArgvAndTupleCollections() {
        for (body in listOf(
            PythonReadOnlyDiagnosticFixtures.collectedArgsBody,
            PythonReadOnlyDiagnosticFixtures.procRecordsBody
        )) assertEquals(body, setOf("/proc"), PythonReadOnlyDiagnostics.readPaths(body))
    }

    @Test fun mergesCompatibleRecordsAppendedThroughTheSameLocalList() {
        val body = """
            from pathlib import Path
            rows = []
            output = rows
            output.append((1, Path('/proc/version').read_text()))
            rows.append((2, Path('/proc/uptime').read_text()))
            for pid, line in rows[:10]:
                print(pid, line.strip())
        """.trimIndent()
        assertEquals(setOf("/proc/version", "/proc/uptime"), PythonReadOnlyDiagnostics.readPaths(body))
    }

    @Test fun acceptsKnownExceptionNamesButNotReboundOrUnknownNames() {
        fun body(exception: String) = """
            from pathlib import Path
            try:
                print(Path('/proc/version').read_text())
            except $exception:
                pass
        """.trimIndent()
        for (name in listOf("Exception", "FileNotFoundError", "PermissionError", "ProcessLookupError", "UnicodeDecodeError")) {
            assertEquals(name, setOf("/proc/version"), PythonReadOnlyDiagnostics.readPaths(body(name)))
            assertNull("rebound $name", PythonReadOnlyDiagnostics.readPaths("$name = 0\n${body(name)}"))
        }
        assertNull(PythonReadOnlyDiagnostics.readPaths(body("(FileNotFoundError, UnknownProcError)")))
    }

    @Test fun appendRequiresAKnownLocalListAndOneDataArgument() {
        for (script in listOf(
            "rows = Path('/proc')\nrows.append('entry')",
            "rows = Path('/proc').iterdir()\nrows.append(Path('/proc'))",
            "rows = ('entry',)\nrows.append('entry')",
            "rows = (x for x in ('entry',))\nrows.append('entry')",
            "rows = []\nrows.append(print)",
            "rows = []\nrows.append(Path('/proc/version').read_text)",
            "rows = []\nrows.append()",
            "rows = []\nrows.append(1, 2)",
            "rows = []\nrows.append(value=1)",
            "rows = []\nrows.extend([1])"
        )) assertNull(script, PythonReadOnlyDiagnostics.readPaths("from pathlib import Path\n$script"))
    }

    @Test fun tupleSlicesCannotBorrowTheOriginalListPositionOrArity() {
        val setup = "rows = []\npair = (rows, 'label')\n"
        assertNotNull(PythonReadOnlyDiagnostics.readPaths(setup + "pair[0].append(1)"))
        assertNull(PythonReadOnlyDiagnostics.readPaths(setup + "pair[1:][0].append(1)"))
        assertNull(PythonReadOnlyDiagnostics.readPaths(setup + "first, second = pair[:1]"))
    }

    @Test fun rejectsIncompatibleShapesMutableElementsAndNonliteralCodecs() {
        for (tail in listOf(
            "rows.append(('pid', 1))\nrows.append(('pid', 'one'))",
            "rows.append((1,))\nrows.append((1, 'command'))",
            "rows.append(None)\nrows.append(1)",
            "rows.append(rows)",
            "other = []\nrows.append((1, other))",
            "rows.append('utf-8')\nprint(b'x'.decode(encoding=rows[0]))",
            "print(b'x'.decode(encoding='utf-8'[1:]))"
        )) assertNull(tail, PythonReadOnlyDiagnostics.readPaths("rows = []\n$tail"))
    }

    @Test fun validatesHandlersFinalizersAndRemainderAfterCollectingReadOnlyData() {
        for ((label, body) in PythonReadOnlyDiagnosticFixtures.rejectedCollectionBodies) {
            assertNull(label, PythonReadOnlyDiagnostics.readPaths(body))
        }
    }

    @Test fun recognizesLiteralReadPathsWithoutOpeningThem() {
        val body = """
            from pathlib import Path
            print(Path('/proc/version').read_text(encoding='utf-8'))
            print(Path('/root/workspace/never-created.py').read_bytes())
        """.trimIndent()
        assertEquals(setOf("/proc/version", "/root/workspace/never-created.py"), PythonReadOnlyDiagnostics.readPaths(body))
    }

    @Test fun encodingKeywordsAreNotSourceEncodingDeclarations() {
        assertNotNull(PythonReadOnlyDiagnostics.readPaths("print(b'x'.decode(encoding='utf-8'))"))
        assertNotNull(PythonReadOnlyDiagnostics.readPaths("from pathlib import Path\nprint(Path('/proc/version').read_text(encoding='utf-8'))"))
    }

    @Test fun rejectsUnsupportedCodeAndRebindingAnywhereInTheBody() {
        val safe = PythonReadOnlyDiagnosticFixtures.procScanBody
        for (tail in listOf(
            "Path('/proc/sys/kernel/hostname').write_text('probe')",
            "Path('/sys/probe').unlink()",
            "open('/proc/sys/probe', 'w').write('x')",
            "f('/system/probe')",
            "exec('opaque')",
            "eval('opaque')",
            "import subprocess",
            "import custom_module",
            "from pathlib import Path as Alias",
            "Path = str",
            "print = str",
            "os.sysconf = str",
            "p.read_text = str",
            "reader = p.read_text",
            "p.read_text(encoding='custom_codec')",
            "'x'.encode(encoding='custom_codec')",
            "b'x'.decode(errors='custom_handler')",
            "getattr(p, 'write_text')('x')",
            "p.__class__",
            "p = p / str(Path)",
            "print('x', file=p)",
            "print(f'{f()}/proc')",
            "def hidden():\n    f('/system/probe')",
            "class Hidden:\n    pass",
            "while True:\n    pass"
        )) assertNull(tail, PythonReadOnlyDiagnostics.readPaths("$safe\n$tail"))
    }

    @Test(timeout = 2_000) fun sharedTypeGraphsHaveABoundedMergeCost() {
        val shared = buildString {
            append("a0=(0,0)\n")
            for (index in 1..26) append("a$index=(a${index - 1},a${index - 1})\n")
            append("a26=a26\n")
        }
        assertNotNull(PythonReadOnlyDiagnostics.readPaths(shared))
        val separate = buildString {
            append("a0=(0,0)\nb0=(1,1)\n")
            for (index in 1..26) {
                append("a$index=(a${index - 1},a${index - 1})\n")
                append("b$index=(b${index - 1},b${index - 1})\n")
            }
            append("a26=b26\n")
        }
        assertNull(PythonReadOnlyDiagnostics.readPaths(separate))
    }

    @Test fun rejectsMalformedOrUnboundedSyntaxRatherThanUsingARecognizedPrefix() {
        for (body in listOf(
            "print('/proc')\nunknown()",
            "print('/proc')\n'''unterminated",
            "print('/proc')\nprint('line\nbreak')",
            "print('/proc')\nif True:\n\tprint(1)",
            "print('/proc')\nif True:\n  print(1)\n print(2)",
            "# coding: unicode_escape\nprint('/proc')",
            "not ".repeat(8_000) + "True",
            "print('/proc')\n" + "(".repeat(64) + "1" + ")".repeat(64),
            "print('/proc')\n" + "pass\n".repeat(8_192)
        )) assertNull(body.take(160), PythonReadOnlyDiagnostics.readPaths(body))
    }
}
