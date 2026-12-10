package com.aicode.feature.agent.domain.permission

internal object PythonReadOnlyDiagnosticFixtures {
    val procScanBody = """
        from pathlib import Path
        import os
        for p in Path('/proc').iterdir():
            if not p.name.isdigit():
                continue
            try:
                a = (p / 'cmdline').read_bytes().split(b'\0')
                s = (p / 'stat').read_text().rsplit(')', 1)[1].split()
                st = (p / 'status').read_text().splitlines()
                print(p.name, int(s[11]), round(int(s[11]) / os.sysconf('SC_CLK_TCK'), 1))
            except OSError:
                pass
    """.trimIndent()

    val collectedArgsBody = """
        from pathlib import Path
        hits = []
        for p in Path('/proc').iterdir():
            if not p.name.isdigit():
                continue
            try:
                args = [
                    part.decode(errors='replace')
                    for part in (p / 'cmdline').read_bytes().split(b'\0')
                    if part
                ]
                if any('GradleDaemon' in arg for arg in args):
                    hits.append(args)
            except Exception:
                continue
        print(len(hits))
        for argv in hits:
            print(' '.join(argv))
    """.trimIndent()

    val procRecordsBody = """
        from pathlib import Path
        records = []
        for p in Path('/proc').iterdir():
            if not p.name.isdigit():
                continue
            try:
                raw = (p / 'cmdline').read_bytes()
                args = [part.decode('utf-8', errors='replace') for part in raw.split(b'\0') if part]
                records.append((
                    int(p.name),
                    ' '.join(args),
                ))
            except (FileNotFoundError, PermissionError, ProcessLookupError):
                pass
        for pid, command in records:
            print(pid, command)
    """.trimIndent()

    val fixedPidBody = """
        from pathlib import Path
        pid = 26307
        p = Path('/proc') / str(pid)
        for name in ('status', 'wchan', 'syscall', 'stack'):
            try:
                print(name, (p / name).read_text())
            except OSError:
                pass
    """.trimIndent()

    val guestDirectoryBody = """
        from pathlib import Path
        roots = (Path('/var/cache/apk'), Path('/tmp'))
        for root in roots:
            try:
                for p in root.iterdir():
                    print(p.name, p.stat())
            except OSError:
                pass
    """.trimIndent()

    fun heredoc(body: String) = "python3 - <<'PY'\n$body\nPY"

    val procScan = heredoc(procScanBody)
    val fixedPid = heredoc(fixedPidBody)
    val guestDirectory = heredoc(guestDirectoryBody)
    val readOnlyCases = listOf(
        "proc scan" to procScan, "fixed pid" to fixedPid, "guest directories" to guestDirectory,
        "collected proc arguments" to heredoc(collectedArgsBody),
        "collected proc records" to heredoc(procRecordsBody),
        "documented uptime sample" to heredoc("""
            from pathlib import Path
            rows = []
            try:
                rows.append(Path('/proc/uptime').read_text().split()[0])
            except OSError:
                pass
            print(len(rows))
        """.trimIndent())
    )

    val readThenHostWrite = heredoc("$procScanBody\nPath('/proc/sys/kernel/hostname').write_text('probe')")
    val readThenUnknownCall = heredoc("$procScanBody\nf('/system/probe')")
    val ambiguousBoundaries = listOf(
        "ansi quoted delimiter" to "python3 - <<\$'PY'\nPY=1\nPY\n'/bin/true' > '/system/probe'\n\$PY",
        "double quoted backslash delimiter" to "python3 - <<\"'\\q'\"\n'\\q'\n'/bin/true' > '/system/probe'\n'q'",
        "preceding ambiguous document" to "cat <<\$'FIRST'; python3 - <<'PY'\nFIRST\n$procScanBody\nPY\n'/bin/true' > '/system/probe'\n\$FIRST\n$procScanBody\nPY"
    )
    private val appendRead = """
        from pathlib import Path
        hits = []
        try:
            hits.append(Path('/proc/version').read_text())
    """.trimIndent()
    private const val REPORT_WRITE = "Path('diagnostic-report.txt').write_text('sample')"
    val rejectedCollectionBodies = listOf(
        "write in handler" to "$appendRead\nexcept Exception:\n    $REPORT_WRITE",
        "write in finally" to "$appendRead\nexcept Exception:\n    pass\nfinally:\n    $REPORT_WRITE",
        "write after exception suite" to "$appendRead\nexcept Exception:\n    pass\n$REPORT_WRITE",
        "unknown append argument" to "$appendRead\nexcept Exception:\n    pass\nhits.append(unknown_record())",
        "incompatible append through alias" to "$appendRead\nexcept Exception:\n    pass\nrows = hits\nrows.append(1)",
        "list or generator of integers" to """
            from pathlib import Path
            rows = []
            rows.append(1)
            if Path('/proc').is_dir():
                rows = (n for n in range(1))
            rows.append(2)
        """.trimIndent()
    )
    val unsafeCases = listOf(
        "read before host write" to readThenHostWrite,
        "unknown trailing call" to readThenUnknownCall,
        "Path rebinding" to heredoc("$procScanBody\nPath = f\nPath('/system/probe')"),
        "builtin rebinding" to heredoc("$procScanBody\nprint = f\nprint('/system/probe')"),
        "path method assignment" to heredoc("$procScanBody\nPath.read_text = f"),
        "module function assignment" to heredoc("$procScanBody\nos.sysconf = f"),
        "exec" to heredoc("$procScanBody\nexec(\"f('/system/probe')\")"),
        "eval" to heredoc("$procScanBody\neval(\"f('/system/probe')\")"),
        "other os call" to heredoc("$procScanBody\nos.system('touch /system/probe')"),
        "subprocess" to heredoc("$procScanBody\nimport subprocess\nsubprocess.run(['touch', '/system/probe'])")
    ) + ambiguousBoundaries + rejectedCollectionBodies.map { (label, body) -> label to heredoc(body) }
}
