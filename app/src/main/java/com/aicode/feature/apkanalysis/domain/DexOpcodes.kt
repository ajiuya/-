package com.aicode.feature.apkanalysis.domain

// Standard on-disk DEX only. Optimized/runtime opcodes must never inherit a guessed width.
// https://source.android.com/docs/core/runtime/dalvik-bytecode
internal enum class DexFormat(val width: Int) {
    F10x(1), F12x(1), F11n(1), F11x(1), F10t(1),
    F20t(2), F22x(2), F21t(2), F21s(2), F21h(2), F21c(2), F23x(2), F22b(2), F22t(2), F22s(2), F22c(2),
    F30t(3), F32x(3), F31i(3), F31t(3), F31c(3), F35c(3), F3rc(3), F45cc(4), F4rcc(4), F51l(5),
}

internal enum class DexPool(val key: String) {
    STRING("string"), TYPE("type"), FIELD("field"), METHOD("method"), PROTO("proto"),
    CALL_SITE("call_site"), METHOD_HANDLE("method_handle"),
}

internal data class DexOpcode(val mnemonic: String, val format: DexFormat, val pool: DexPool?)

private val dexOpcodes = arrayOfNulls<DexOpcode>(256).apply {
    fun group(first: Int, format: DexFormat, names: String, pool: DexPool? = null) {
        names.split(' ').forEachIndexed { i, name ->
            check(this[first + i] == null && name.isNotBlank())
            this[first + i] = DexOpcode(name, format, pool)
        }
    }
    group(0x00, DexFormat.F10x, "nop")
    listOf("move", "move-wide", "move-object").forEachIndexed { i, name ->
        group(0x01 + 3 * i, DexFormat.F12x, name)
        group(0x02 + 3 * i, DexFormat.F22x, "$name/from16")
        group(0x03 + 3 * i, DexFormat.F32x, "$name/16")
    }
    group(0x0a, DexFormat.F11x, "move-result move-result-wide move-result-object move-exception")
    group(0x0e, DexFormat.F10x, "return-void")
    group(0x0f, DexFormat.F11x, "return return-wide return-object")
    group(0x12, DexFormat.F11n, "const/4")
    group(0x13, DexFormat.F21s, "const/16")
    group(0x14, DexFormat.F31i, "const")
    group(0x15, DexFormat.F21h, "const/high16")
    group(0x16, DexFormat.F21s, "const-wide/16")
    group(0x17, DexFormat.F31i, "const-wide/32")
    group(0x18, DexFormat.F51l, "const-wide")
    group(0x19, DexFormat.F21h, "const-wide/high16")
    group(0x1a, DexFormat.F21c, "const-string", DexPool.STRING)
    group(0x1b, DexFormat.F31c, "const-string/jumbo", DexPool.STRING)
    group(0x1c, DexFormat.F21c, "const-class", DexPool.TYPE)
    group(0x1d, DexFormat.F11x, "monitor-enter monitor-exit")
    group(0x1f, DexFormat.F21c, "check-cast", DexPool.TYPE)
    group(0x20, DexFormat.F22c, "instance-of", DexPool.TYPE)
    group(0x21, DexFormat.F12x, "array-length")
    group(0x22, DexFormat.F21c, "new-instance", DexPool.TYPE)
    group(0x23, DexFormat.F22c, "new-array", DexPool.TYPE)
    group(0x24, DexFormat.F35c, "filled-new-array", DexPool.TYPE)
    group(0x25, DexFormat.F3rc, "filled-new-array/range", DexPool.TYPE)
    group(0x26, DexFormat.F31t, "fill-array-data")
    group(0x27, DexFormat.F11x, "throw")
    group(0x28, DexFormat.F10t, "goto")
    group(0x29, DexFormat.F20t, "goto/16")
    group(0x2a, DexFormat.F30t, "goto/32")
    group(0x2b, DexFormat.F31t, "packed-switch sparse-switch")
    group(0x2d, DexFormat.F23x, "cmpl-float cmpg-float cmpl-double cmpg-double cmp-long")
    group(0x32, DexFormat.F22t, "if-eq if-ne if-lt if-ge if-gt if-le")
    group(0x38, DexFormat.F21t, "if-eqz if-nez if-ltz if-gez if-gtz if-lez")
    val variants = listOf("", "-wide", "-object", "-boolean", "-byte", "-char", "-short")
    fun accessors(prefix: String) = listOf("get", "put").flatMap { op -> variants.map { "$prefix$op$it" } }.joinToString(" ")
    group(0x44, DexFormat.F23x, accessors("a"))
    group(0x52, DexFormat.F22c, accessors("i"), DexPool.FIELD)
    group(0x60, DexFormat.F21c, accessors("s"), DexPool.FIELD)
    val invokes = listOf("virtual", "super", "direct", "static", "interface")
    group(0x6e, DexFormat.F35c, invokes.joinToString(" ") { "invoke-$it" }, DexPool.METHOD)
    group(0x74, DexFormat.F3rc, invokes.joinToString(" ") { "invoke-$it/range" }, DexPool.METHOD)
    group(0x7b, DexFormat.F12x, "neg-int not-int neg-long not-long neg-float neg-double " +
        "int-to-long int-to-float int-to-double long-to-int long-to-float long-to-double " +
        "float-to-int float-to-long float-to-double double-to-int double-to-long double-to-float " +
        "int-to-byte int-to-char int-to-short")
    val math = listOf("add", "sub", "mul", "div", "rem")
    val integer = math + listOf("and", "or", "xor", "shl", "shr", "ushr")
    val binary = integer.map { "$it-int" } + integer.map { "$it-long" } + math.map { "$it-float" } + math.map { "$it-double" }
    group(0x90, DexFormat.F23x, binary.joinToString(" "))
    group(0xb0, DexFormat.F12x, binary.joinToString(" ") { "$it/2addr" })
    group(0xd0, DexFormat.F22s, integer.take(8).joinToString(" ") { if (it == "sub") "rsub-int" else "$it-int/lit16" })
    group(0xd8, DexFormat.F22b, integer.joinToString(" ") { if (it == "sub") "rsub-int/lit8" else "$it-int/lit8" })
    group(0xfa, DexFormat.F45cc, "invoke-polymorphic", DexPool.METHOD)
    group(0xfb, DexFormat.F4rcc, "invoke-polymorphic/range", DexPool.METHOD)
    group(0xfc, DexFormat.F35c, "invoke-custom", DexPool.CALL_SITE)
    group(0xfd, DexFormat.F3rc, "invoke-custom/range", DexPool.CALL_SITE)
    group(0xfe, DexFormat.F21c, "const-method-handle", DexPool.METHOD_HANDLE)
    group(0xff, DexFormat.F21c, "const-method-type", DexPool.PROTO)
}

internal fun dexOpcode(opcode: Int, version: String): DexOpcode? = when {
    opcode >= 0xfe && version < "039" -> null
    opcode >= 0xfa && version < "038" -> null
    else -> dexOpcodes.getOrNull(opcode)
}
