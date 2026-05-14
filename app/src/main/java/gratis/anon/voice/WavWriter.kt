package gratis.anon.voice

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal little-endian PCM WAV encoder. We write the header first with a
 * placeholder data-length, append the PCM as 16-bit signed samples while
 * recording, and patch the two length fields at close time.
 *
 * Mono only; matches what AudioRecord/AudioTrack use.
 */
class WavWriter(file: File, private val sampleRate: Int) : AutoCloseable {

    private val raf = java.io.RandomAccessFile(file, "rw")
    private var dataBytes = 0L

    init {
        // RIFF chunk
        raf.write("RIFF".toByteArray())
        raf.write(intLE(0))                  // file size - 8 (patched at close)
        raf.write("WAVE".toByteArray())
        // fmt subchunk
        raf.write("fmt ".toByteArray())
        raf.write(intLE(16))                 // subchunk1 size
        raf.write(shortLE(1))                // PCM format
        raf.write(shortLE(1))                // num channels (mono)
        raf.write(intLE(sampleRate))
        raf.write(intLE(sampleRate * 2))     // byte rate (16-bit mono)
        raf.write(shortLE(2))                // block align
        raf.write(shortLE(16))               // bits per sample
        // data subchunk header
        raf.write("data".toByteArray())
        raf.write(intLE(0))                  // data size (patched at close)
    }

    fun writeShorts(buf: ShortArray, count: Int) {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(buf[i])
        raf.write(bb.array())
        dataBytes += count * 2L
    }

    override fun close() {
        // Patch RIFF size at offset 4
        raf.seek(4)
        raf.write(intLE((36 + dataBytes).toInt()))
        // Patch data size at offset 40
        raf.seek(40)
        raf.write(intLE(dataBytes.toInt()))
        raf.close()
    }

    private fun intLE(v: Int) = ByteBuffer.allocate(4)
        .order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun shortLE(v: Int) = ByteBuffer.allocate(2)
        .order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
}
