package app.miraclescroll.importflow

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.posix.memcpy

/** Copy the complete luma plane in one crossing. The tracker may retain it after the frame is released. */
@OptIn(ExperimentalForeignApi::class)
object SampleBytes {
    fun copy(data: NSData): ByteArray {
        if (data.length == 0uL || data.length > Int.MAX_VALUE.toULong()) return byteArrayOf()
        return ByteArray(data.length.toInt()).also { result ->
            result.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        }
    }
}
