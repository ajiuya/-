package com.aicode.feature.apkanalysis.domain

import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DexInstructionsTest {
    private fun decode(vararg words: Int, registers: Int = 16, version: String = "039", total: Long = words.size.toLong()) =
        decodeDexInstructions(words, total, registers, version)

    @Test fun versionedInstructionsAndReservedOpcodesAreDistinct() {
        for (version in listOf("035", "037", "038", "039", "040")) {
            val supported = (0..255).filter { dexOpcode(it, version) != null }
            val end = when (version) { "035", "037" -> 0xe2; "038" -> 0xfd; else -> 0xff }
            assertEquals((0..end).filter { it !in 0x3e..0x43 && it != 0x73 && it !in 0x79..0x7a && it !in 0xe3..0xf9 }, supported)
        }
        assertEquals("unsupported_opcode", decode(0x00fa, 0, 0, 0, version = "037").stopReason)
        assertEquals("unsupported_opcode", decode(0x00ff, 0, version = "038").stopReason)
        assertEquals("const-method-handle", decode(0x00fe, 1).rows.single().mnemonic)
        assertEquals("invoke-custom", decode(0x00fc, 0, 0, version = "038").rows.single().mnemonic)
    }

    @Test fun allMulticodeUnitFormatsRejectEveryShortRead() {
        for (op in 0..255) {
            val spec = dexOpcode(op, "039") ?: continue
            for (length in 1 until spec.format.width) {
                val words = IntArray(length).apply { this[0] = op }
                val short = decode(*words)
                assertEquals(spec.mnemonic, "truncated_instruction", short.stopReason)
                assertEquals(0, short.decodedUnits)
                assertEquals("preview_limit", decode(*words, total = spec.format.width.toLong()).stopReason)
            }
        }
    }

    @Test fun literalSignExtensionAndHighWordsPreserveBits() {
        val decoded = decode(0x8f12, 0x0113, 0xffff, 0x0214, 0x1234, 0x8000, 0x0315, 0xffff,
            0x0419, 0x8000, 0x0618, 0xffff, 0xffff, 0xffff, 0xffff, 0x08d8, 0x8003, 0x21d1, 0xfffe, 0x000e)
        assertNull(decoded.stopReason)
        assertEquals(listOf(0, 1, 3, 6, 8, 10, 15, 17, 19), decoded.rows.map { it.address })
        assertEquals(listOf("v15, #-8", "v1, #-1", "v2, #-2147478988", "v3, #-65536", "v4, #${Long.MIN_VALUE}",
            "v6, #-1", "v8, v3, #-128", "v1, v2, #-2", ""), decoded.rows.map { it.operands })
        assertEquals("rsub-int", decoded.rows[7].mnemonic)
        assertEquals("0e", decoded.rows.last().opcodeHex)
        assertEquals(20, decoded.decodedUnits)
    }

    @Test fun moveAndWideRegisterValidationDistinguishesShiftDistance() {
        val moves = decode(0x2101, 0xff02, 300, 0x0003, 255, 399, registers = 400)
        assertEquals(listOf("v1, v2", "v255, v300", "v255, v399"), moves.rows.map { it.operands })
        assertTrue(decode(0x00a3, 0x0200, 0x20c5, 0x2081, 0x0284, registers = 3).complete)
        for (bad in listOf(intArrayOf(0x020b), intArrayOf(0x0206, 0, 0), intArrayOf(0x0006, 0, 2),
            intArrayOf(0x009b, 0x0200), intArrayOf(0x20bb), intArrayOf(0x0204), intArrayOf(0x0084 + 0x2000),
            intArrayOf(0x0200 + 0x45, 0x0100), intArrayOf(0x0200 + 0x61, 0), intArrayOf(0x030f))) {
            assertEquals(bad.contentToString(), "invalid_operands", decode(*bad, registers = 3).stopReason)
        }
        assertTrue(decode(0x000e, registers = 0).complete)
    }

    @Test fun invocationListsRangesJumboIndicesAndSecondaryPrototypes() {
        val preview = decode(0x5472, 200, 0x3210, 0x0377, 17, 250, 0x20fa, 23, 0x0021, 9,
            0x02fb, 24, 7, 10, 0x001b, 0xabcd, 0xffff, 0x00fd, 6, 0, registers = 253)
        assertTrue(preview.complete)
        assertFalse(preview.referencesComplete)
        assertEquals(listOf("{v0, v1, v2, v3, v4}, method@200", "{v250 .. v252}, method@17",
            "{v1, v2}, method@23, proto@9", "{v7 .. v8}, method@24, proto@10",
            "v0, string@4294945741", "{}, call_site@6"), preview.rows.map { it.operands })
        assertEquals(listOf(DexPool.METHOD, DexPool.PROTO), preview.rows[2].references.map { it.pool })
        assertEquals(0xffff_abcdL, preview.rows[4].references.single().index)
        assertEquals("invalid_operands", decode(0x606e, 0, 0).stopReason)
        assertEquals("invalid_operands", decode(0x5f6e, 0, 0x3210, registers = 5).stopReason)
        assertEquals("invalid_operands", decode(0x0274, 0, 0xfffe, registers = 0xffff).stopReason)
    }

    @Test fun targetsUseSignedDeltasFromCurrentRowAndRequireBoundaries() {
        val preview = decode(0x0328, 0x0138, 0xffff, 0x2132, 0xfffe, 0x0029, 0xfffb, 0x002a, 0, 0)
        assertTrue(preview.complete)
        assertEquals(listOf(3, 0, 1, 0, 7), preview.rows.map { it.target })
        assertEquals("v1, v2, 0x0001", preview.rows[2].operands)
        for (invalid in listOf(intArrayOf(0x0028), intArrayOf(0x0138, 0), intArrayOf(0x0228, 0x0013, 0),
            intArrayOf(0x0228, 0), intArrayOf(0x0228, 0, 0x0200, 0))) {
            assertEquals("invalid_target", decode(*invalid).stopReason)
        }
        val broken = decode(0x0012, 0x0228, 0x0013, 1, 0x000e)
        assertEquals(listOf("const/4"), broken.rows.map { it.mnemonic })
        assertEquals(1, broken.decodedUnits)
        assertEquals("preview_limit", decode(0x0328, total = 4).stopReason)
        assertEquals("invalid_operands", decode(0, 0x002a, 0xffff, 0x7fff).stopReason)
        assertEquals("invalid_operands", decode(0xff28).stopReason)
    }

    @Test fun payloadsAreSingleDataRowsWithExactExtentAndAlignment() {
        val preview = decode(0x002b, 4, 0, 0x000e, 0x0100, 1, 42, 0, 3, 0,
            0x002c, 4, 0, 0x000e, 0x0200, 1, 42, 0, 3, 0,
            0x0026, 4, 0, 0x000e, 0x0300, 1, 3, 0, 0xabcd, 0x00ef, 0x000e)
        assertTrue(preview.complete)
        val data = preview.rows.filter { it.isPayload }
        assertEquals(listOf(4, 14, 24), data.map { it.address })
        assertEquals(listOf("0100", "0200", "0300"), data.map { it.opcodeHex })
        assertEquals(listOf(6, 6, 6), data.map { it.width })
        assertEquals(listOf("packed-switch-payload", "sparse-switch-payload", "fill-array-data-payload"), data.map { it.mnemonic })
        assertEquals("size=3, elementWidth=1", data.last().operands)
        assertEquals(30, preview.rows.last().address)
        assertEquals("invalid_target", decode(0x002b, 4, 0, 0, 0x0200, 0).stopReason)
        assertEquals("invalid_target", decode(0x0026, 5, 0, total = 10).stopReason)
        assertEquals("invalid_payload", decode(0, 0x0100, 0, 0, 0).stopReason)
    }

    @Test fun malformedPayloadsAreBoundedAndDistinctFromPreviewTruncation() {
        assertEquals("invalid_payload", decode(0x0400).stopReason)
        assertEquals("invalid_payload", decode(0x0300, 3, 4, 0).stopReason)
        assertEquals("truncated_payload", decode(0x0300, 8, 0xffff, 0xffff).stopReason)
        assertEquals("truncated_payload", decode(0x0100, 0, 0).stopReason)
        assertEquals("truncated_payload", decode(0x0200, 0xffff).stopReason)
        assertEquals("truncated_payload", decode(0x0300, 1, 3).stopReason)
        assertEquals("preview_limit", decode(0x0300, 1, 3, total = 6).stopReason)
        assertEquals("preview_limit", decode(0x0300, 8, 200, 0, total = 804).stopReason)
    }

    @Test fun invalidOrUnknownInputNeverBecomesAnInventedInstruction() {
        assertEquals("empty_code", decode().stopReason)
        assertEquals("invalid_input", decode(0, total = 0).stopReason)
        assertEquals("invalid_input", decode(-1).stopReason)
        assertEquals("invalid_input", decode(0x10000).stopReason)
        assertEquals("invalid_input", decode(0, registers = -1).stopReason)
        assertEquals("invalid_input", decode(*IntArray(513)).stopReason)
        assertEquals(512, decode(*IntArray(512)).decodedUnits)
        assertEquals("preview_limit", decode(*IntArray(512), total = 513).stopReason)
        val result = decode(0x0012, 0x0073, 0x000e)
        assertEquals("unsupported_opcode", result.stopReason)
        assertEquals(1, result.rows.size)
        assertEquals("invalid_operands", decode(0x010e).stopReason)
        assertEquals("invalid_operands", decode(0x0129, 0).stopReason)
        assertEquals("truncated_instruction", decode(0x0012, 0x0018, 0).stopReason)
    }

    @Test fun cancellationInterruptsDecodingAndReferenceLookup() {
        val cancelled = CancellationException("cancel")
        var calls = 0
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            decodeDexInstructions(IntArray(512), 512, 0, "039") { if (++calls == 4) throw cancelled }
        })
        assertEquals(4, calls)
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            decodeDexInstructions(intArrayOf(0x001a, 0), 2, 1, "039", resolve = { _, _ -> throw cancelled })
        })
    }
}
