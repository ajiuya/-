package com.aicode.feature.apkanalysis.domain

internal class ApkProto(private val data: ByteArray, private val checkpoint: () -> Unit = {}) {
    fun fields(visit: (number: Int, wire: Int, value: Long, bytes: ByteArray?) -> Unit) {
        var index = 0
        var count = 0
        fun varint(): Long {
            var n = 0L
            for (shift in 0..63 step 7) {
                if (index >= data.size) throw ApkDecodeFailed()
                val b = data[index++].toInt() and 255
                if (shift == 63 && b > 1) throw ApkDecodeFailed()
                n = n or ((b and 127).toLong() shl shift)
                if (b < 128) return n
            }
            throw ApkDecodeFailed()
        }
        fun fixed(size: Int): Long {
            if (size > data.size - index) throw ApkDecodeFailed()
            var n = 0L
            repeat(size) { n = n or ((data[index++].toLong() and 255L) shl (it * 8)) }
            return n
        }
        while (index < data.size) {
            if (count % 256 == 0) checkpoint()
            if (++count > 500_000) throw ApkLimitExceeded()
            val tag = varint()
            if (tag !in 8L..0xffff_ffffL) throw ApkDecodeFailed()
            val number = (tag ushr 3).toInt()
            when (val wire = tag.toInt() and 7) {
                0 -> visit(number, wire, varint(), null)
                1 -> visit(number, wire, fixed(8), null)
                2 -> {
                    val length = varint()
                    if (length !in 0L..(data.size - index).toLong()) throw ApkDecodeFailed()
                    val end = index + length.toInt()
                    visit(number, wire, 0L, data.copyOfRange(index, end))
                    index = end
                }
                5 -> visit(number, wire, fixed(4), null)
                else -> throw ApkDecodeFailed()
            }
        }
    }
}
