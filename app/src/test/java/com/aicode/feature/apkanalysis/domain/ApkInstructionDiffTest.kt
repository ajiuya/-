package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.MethodHandleType
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableCallSiteReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodHandleReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodProtoReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableIntEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableLongEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkInstructionDiffTest {
    @get:Rule val cache = TemporaryFolder()

    private fun apk(
        shifted: Boolean = false, range: Boolean = false, name: String = "render", resultType: String = "V",
        bootstrap: String = "link", argument: EncodedValue = ImmutableIntEncodedValue(7),
    ): ByteArray {
        val linker = ImmutableMethodReference("Ldemo/Linker;", bootstrap, listOf("Ljava/lang/invoke/MethodHandles\$Lookup;",
            "Ljava/lang/String;", "Ljava/lang/invoke/MethodType;", "Ljava/lang/Object;"), "Ljava/lang/invoke/CallSite;")
        val handle = ImmutableMethodHandleReference(MethodHandleType.INVOKE_STATIC, linker)
        val proto = ImmutableMethodProtoReference(emptyList<String>(), resultType)
        fun method(member: String, invoked: String): ImmutableMethod {
            val site = ImmutableCallSiteReference(member, handle, invoked, proto, listOf(argument))
            val invoke = if (range) ImmutableInstruction3rc(Opcode.INVOKE_CUSTOM_RANGE, 0, 0, site)
                else ImmutableInstruction35c(Opcode.INVOKE_CUSTOM, 0, 0, 0, 0, 0, 0, site)
            val code = ImmutableMethodImplementation(1, listOf(invoke, ImmutableInstruction10x(Opcode.RETURN_VOID)),
                emptyList(), emptyList())
            return ImmutableMethod("Ldemo/Owner;", member, emptyList(), "V", 9, emptySet(), emptySet(), code)
        }
        val methods = buildList {
            if (shifted) add(method("first", "other"))
            add(method("target", name))
        }
        val cls = ImmutableClassDef("Ldemo/Owner;", 1, "Ljava/lang/Object;", emptyList(), null, emptySet(), emptyList(), methods)
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.forApi(28), listOf(cls)))
        val dex = store.data
        assertEquals(name, DexBackedDexFile(null, dex).callSiteSection[if (shifted) 1 else 0].methodName)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(dex)
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun diff(old: ByteArray, new: ByteArray, section: String): JsonObject {
        val request = requireNotNull(ApkQuery.parse(ApkTool.METHOD_DIFF, buildJsonObject {
            put("path", "~/workspace/new.apk")
            put("basePath", "~/workspace/old.apk")
            put("section", section)
            if (section == "instructions") {
                put("className", "demo.Owner")
                put("memberName", "target")
                put("descriptor", "()V")
                put("expectedSha256", MessageDigest.getInstance("SHA-256").digest(new).digestHex())
                put("expectedBaseSha256", MessageDigest.getInstance("SHA-256").digest(old).digestHex())
            }
        }))
        return request.inspect(cache.root, { new.inputStream() }, {}, { old.inputStream() }) { error("Unexpected signer lookup") }
    }

    @Test fun ignoresCallSiteRenumberingWhenAnUnrelatedMethodIsInserted() {
        for (range in listOf(false, true)) {
            val old = apk(range = range)
            val new = apk(shifted = true, range = range)
            val changes = diff(old, new, "changes")
            assertEquals(JsonPrimitive(true), changes["complete"])
            assertEquals(JsonPrimitive(0), changes["modified"])
            assertEquals(JsonPrimitive(1), changes["added"])
            assertEquals(JsonPrimitive("first"), changes.getValue("items").jsonArray.single().jsonObject["methodName"])
            val instructions = diff(old, new, "instructions")
            assertEquals(JsonPrimitive(true), instructions["complete"])
            assertTrue(instructions.getValue("items").jsonArray.isEmpty())
        }
    }

    @Test fun keepsDynamicNameProtoBootstrapAndTypedArgumentsInBothDiffs() {
        val old = apk()
        for (new in listOf(apk(name = "draw"), apk(resultType = "I"), apk(bootstrap = "linkOther"),
                apk(argument = ImmutableIntEncodedValue(8)), apk(argument = ImmutableLongEncodedValue(7)))) {
            val changes = diff(old, new, "changes")
            assertEquals(JsonPrimitive(true), changes["complete"])
            assertEquals(JsonPrimitive(1), changes["modified"])
            val instructions = diff(old, new, "instructions")
            assertEquals(JsonPrimitive(true), instructions["complete"])
            val rows = instructions.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("removed", "added").map(::JsonPrimitive), rows.map { it["change"] })
            assertTrue(rows.all { it["address"] == JsonPrimitive(0) })
            assertFalse(rows.toString().contains("call_site_0"))
        }
    }

    @Test fun longBootstrapArgumentsCannotBypassTheInstructionOutputLimit() {
        val instructions = diff(apk(), apk(argument = ImmutableStringEncodedValue("x".repeat(4097))), "instructions")
        assertEquals(JsonPrimitive(false), instructions["available"])
        assertEquals(JsonPrimitive(false), instructions["complete"])
        assertTrue(instructions.getValue("items").jsonArray.isEmpty())
    }
}
