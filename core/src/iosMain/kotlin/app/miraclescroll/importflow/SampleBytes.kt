package app.miraclescroll.importflow

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.posix.memcpy

/** Copy the complete luma plane in one crossing. The tracker may retain it after the frame is released. */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
object SampleBytes {
    fun data(bytes: ByteArray): NSData = bytes.usePinned {
        NSData.create(bytes = if (bytes.isEmpty()) null else it.addressOf(0), length = bytes.size.toULong())
    }

    fun copy(data: NSData): ByteArray {
        if (data.length == 0uL || data.length > Int.MAX_VALUE.toULong()) return byteArrayOf()
        return ByteArray(data.length.toInt()).also { result ->
            result.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        }
    }
}
