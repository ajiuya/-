package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.CallbackFixture.cls
import com.aicode.feature.apkanalysis.domain.CallbackFixture.dex
import com.aicode.feature.apkanalysis.domain.CallbackFixture.method
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal object CallbackFixture {
    fun method(
        owner: String, name: String, args: List<String> = emptyList(), result: String = "V", flags: Int = 1,
        code: List<Instruction> = emptyList(),
    ): ImmutableMethod {
        val end = when (result) {
            "V" -> listOf(ImmutableInstruction10x(Opcode.RETURN_VOID))
            "Z" -> listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 1), ImmutableInstruction11x(Opcode.RETURN, 0))
            else -> listOf(ImmutableInstruction11n(Opcode.CONST_4, 0, 0), ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0))
        }
        return ImmutableMethod(owner, name, args.map { ImmutableMethodParameter(it, emptySet(), null) }, result, flags,
            emptySet(), emptySet(), ImmutableMethodImplementation(6, code + end, emptyList(), emptyList()))
    }
    fun cls(owner: String, base: String, vararg methods: ImmutableMethod) =
        ImmutableClassDef(owner, 1, base, emptyList(), null, emptySet(), emptyList(), methods.toList())
    fun dex(vararg classes: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes.toList()))
        return store.data
    }
}

class ApkLifecycleAnalysisTest {
    @get:Rule val cache = TemporaryFolder()
    private val bundle = "Landroid/os/Bundle;"
    private val app = "Lsample/App;"
    private val worker = "Lsample/Warm;"
    private val home = "Lsample/Home;"
    private val parent = "Lsample/Base;"
    private val provider = "Lsample/Store;"
    private val service = "Lsample/Sync;"
    private val fragment = "Lsample/Panel;"
    private val launcher = Node("category", mapOf("name" to "android.intent.category.LAUNCHER"))
    private val main = Node("action", mapOf("name" to "android.intent.action.MAIN"))
    private val manifest = xml(Node("manifest", mapOf("package" to "sample"), listOf(
        Node("application", mapOf("name" to ".App"), listOf(
            Node("activity", mapOf("name" to "Home"), listOf(
                Node("intent-filter", children = listOf(main)), Node("intent-filter", children = listOf(launcher)),
            )),
            Node("activity-alias", mapOf("name" to ".Shortcut", "targetActivity" to ".Home"), listOf(
                Node("intent-filter", children = listOf(launcher, main)),
            )),
            Node("provider", mapOf("name" to ".Store", "process" to ":storage")),
            Node("service", mapOf("name" to "sample.Sync")),
        )),
    )))
    private val invoke = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
        ImmutableMethodReference(worker, "run", emptyList(), "V"))
    private val code = dex(
        cls(app, "Landroid/app/Application;", method(app, "onCreate", code = listOf(invoke))),
        cls(provider, "Landroid/content/ContentProvider;", method(provider, "onCreate", result = "Z"), method(provider, "onCreate")),
        cls(home, parent, method(home, "onCreate", listOf("I")), method(home, "onResume"), method(home, "onStart", flags = 9)),
        cls(service, "Landroid/app/Service;", method(service, "onDestroy")),
        cls(fragment, "Landroidx/fragment/app/Fragment;", method(fragment, "onDestroyView")),
    )
    private val more = dex(
        cls(parent, "Landroid/app/Activity;", method(parent, "onResume"), method(parent, "onCreate", listOf(bundle), code = listOf(
            ImmutableInstruction35c(Opcode.INVOKE_SUPER, 2, 4, 5, 0, 0, 0,
                ImmutableMethodReference("Landroid/app/Activity;", "onCreate", listOf(bundle), "V")),
        ))),
        cls(worker, "Ljava/lang/Object;", method(worker, "run", flags = 9, code = listOf(
            invoke,
            ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("excluded-lib-name")),
            ImmutableInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0,
                ImmutableMethodReference("Ljava/lang/System;", "loadLibrary", listOf("Ljava/lang/String;"), "V")),
        ))),
    )
    private val data = apk("classes.dex" to code, "classes2.dex" to more, manifest = manifest)

    @Test fun startupResolvesSameFilterAliasAndFollowsExactCrossDexCallsWithinDepth() {
        val result = inspect(cache.root, ApkTool.STARTUP, data, "depth" to 4)
        assertEquals("true", result.value("complete"))
        val roots = result.rows().filter { it.value("kind") == "component" }
        assertEquals(listOf("sample.App", "sample.Shortcut", "sample.Store"), roots.map { it.value("componentName") })
        assertEquals("sample.Home", roots[1].value("targetActivity"))
        assertEquals("launcher_filter", roots[1].value("entryEvidence"))
        assertEquals(":storage", roots.last().value("process"))
        val entry = result.rows().single { it.value("kind") == "entry" && it.value("componentType") == "provider" }
        assertEquals("()Z", entry.value("descriptor"))
        val cost = result.rows().single { "potentialCost" in it }
        assertEquals("2", cost.value("depth"))
        assertEquals("classes2.dex", cost.value("dex"))
        assertEquals("native_load", cost.value("potentialCost"))
        assertEquals("5", cost.value("address"))
        assertEquals(listOf("onCreate", "run", "loadLibrary"), cost.getValue("path").jsonArray.map { it.jsonObject.value("memberName") })
        assertFalse(result.toString().contains("excluded-lib-name"))
        assertEquals(listOf(cost), inspect(cache.root, ApkTool.STARTUP, data, "query" to "LOADlibrary").rows())
        assertTrue(inspect(cache.root, ApkTool.STARTUP, data, "depth" to 1, "query" to "native_load").rows().isEmpty())
    }

    @Test fun callbacksResolveNearestOverrideAndDistinguishSuperAndWrongSignatures() {
        val result = inspect(cache.root, ApkTool.LIFECYCLE, data, "query" to "sample.Home")
        val home = result.rows().filter { it.value("componentType") == "activity" }
        val methods = home.filter { it.value("kind") == "callback" }
        assertEquals(setOf("onCreate", "onResume"), methods.map { it.value("memberName") }.toSet())
        assertEquals(2, methods.size)
        val create = methods.single { it.value("memberName") == "onCreate" }
        assertEquals("true", create.value("inherited"))
        assertEquals("sample.Base", create.value("className"))
        assertEquals("($bundle)V", create.value("descriptor"))
        assertEquals("false", methods.single { it.value("memberName") == "onResume" }.value("inherited"))
        val call = home.single { it.value("kind") == "callback_call" }
        assertEquals("true", call.value("superCall"))
        assertEquals("android.app.Activity", call.value("calleeClass"))
        assertEquals(create.value("methodIndex"), call.value("methodIndex"))
        val service = inspect(cache.root, ApkTool.LIFECYCLE, data, "query" to "sync").rows()
        assertEquals("onDestroy", service.single { it.value("kind") == "callback" }.value("memberName"))
        val fragment = inspect(cache.root, ApkTool.LIFECYCLE, data, "query" to "panel").rows()
        assertEquals("onDestroyView", fragment.single { it.value("kind") == "callback" }.value("memberName"))
    }

    @Test fun initializationMetadataRequiresProviderContextAndHasSeparateEvidence() {
        val init = "Lsample/Init;"
        val metadata = Node("meta-data", mapOf("name" to "sample.Init", "value" to "androidx.startup"))
        val source = xml(Node("manifest", mapOf("package" to "sample"), listOf(Node("application", children = listOf(
            metadata, Node("provider", mapOf("name" to "androidx.startup.InitializationProvider"), listOf(metadata)),
        )))))
        val initializer = cls(init, "Ljava/lang/Object;", method(init, "create", listOf("Landroid/content/Context;"), "Ljava/lang/Object;"))
        val apk = apk("classes.dex" to dex(initializer), manifest = source)
        val result = inspect(cache.root, ApkTool.STARTUP, apk, "query" to "sample.Init")
        val entry = result.rows().single { it.value("kind") == "entry" }
        assertEquals("androidx_startup_metadata", entry.value("entryEvidence"))
        assertEquals("create", entry.value("memberName"))
        assertEquals("false", result.value("complete"))
    }

    @Test fun duplicateClassesAndMissingManifestsDoNotCreateFalseChains() {
        val duplicate = apk("classes.dex" to code, "classes2.dex" to code, manifest = manifest)
        val result = inspect(cache.root, ApkTool.STARTUP, duplicate)
        assertEquals("true", result.value("ambiguousDefinitions"))
        assertTrue(result.rows().all { it.value("kind") == "component" })
        val missing = inspect(cache.root, ApkTool.STARTUP, apk(manifest = ByteArray(4)))
        assertEquals("false", missing.value("complete"))
        assertTrue(missing.rows().isEmpty())
        for (tool in listOf(ApkTool.STARTUP, ApkTool.LIFECYCLE)) {
            val query = ApkQuery.parse(tool, mapOf("path" to JsonPrimitive("~/workspace/a.apk")))!!
            val study = ApkStudy(query, cache.root, "", "", emptyMap()) { throw CancellationException() }
            assertThrows(CancellationException::class.java) { if (tool == ApkTool.STARTUP) study.startup() else study.lifecycle() }
        }
    }
}
