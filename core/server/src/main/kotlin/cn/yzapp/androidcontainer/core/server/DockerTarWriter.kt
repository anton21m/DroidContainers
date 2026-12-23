/**
 * Tar stream writer for Docker container archive endpoints (`docker cp`).
 *
 * Feature overview:
 * Implements POSIX UStar tar archive generation in pure Kotlin for streaming files and
 * directories out of container rootfs trees when handling `GET /containers/{id}/archive`.
 *
 * Each entry is written as a 512-byte UStar header block, followed by the raw file payload
 * (padded with zeros to the next 512-byte boundary). The archive concludes with two 512-byte
 * zero blocks per the POSIX standard.
 */
package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.AppLogger
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream

internal object DockerTarWriter {
    private const val TAG = "TarWriter"
    private const val BLOCK_SIZE = 512

    /**
     * Writes [targetFile] (file or directory) as a tar archive to [outputStream].
     * The root entry name in the archive will be [archiveName].
     */
    fun writeArchive(targetFile: File, archiveName: String, outputStream: OutputStream) {
        AppLogger.i(TAG, "writeArchive file=${targetFile.path} archiveName=$archiveName")
        if (targetFile.isDirectory) {
            writeDirectory(targetFile, archiveName.trimEnd('/'), outputStream)
        } else if (targetFile.isFile) {
            writeFile(targetFile, archiveName, outputStream)
        }
        // Write two 512-byte zero blocks as tar trailer
        outputStream.write(ByteArray(BLOCK_SIZE * 2))
        outputStream.flush()
    }

    private fun writeDirectory(dir: File, baseName: String, output: OutputStream) {
        writeHeader(
            name = "$baseName/",
            size = 0L,
            typeFlag = '5'.code.toByte(),
            mode = 0b111_101_101L,
            lastModified = dir.lastModified(),
            output = output,
        )
        val children = dir.listFiles() ?: return
        for (child in children) {
            val childName = "$baseName/${child.name}"
            if (child.isDirectory) {
                writeDirectory(child, childName, output)
            } else if (child.isFile) {
                writeFile(child, childName, output)
            }
        }
    }

    private fun writeFile(file: File, name: String, output: OutputStream) {
        val size = file.length()
        writeHeader(
            name = name,
            size = size,
            typeFlag = '0'.code.toByte(),
            mode = if (file.canExecute()) 0b111_101_101L else 0b110_100_100L,
            lastModified = file.lastModified(),
            output = output,
        )
        FileInputStream(file).buffered(32 * 1024).use { input ->
            val buf = ByteArray(32 * 1024)
            var remaining = size
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                remaining -= n
            }
        }
        val remainder = (size % BLOCK_SIZE).toInt()
        if (remainder != 0) {
            output.write(ByteArray(BLOCK_SIZE - remainder))
        }
    }

    private fun writeHeader(
        name: String,
        size: Long,
        typeFlag: Byte,
        mode: Long,
        lastModified: Long,
        output: OutputStream,
    ) {
        val header = ByteArray(BLOCK_SIZE)
        val nameBytes = name.take(99).toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)

        writeOctal(header, 100, 8, mode)
        writeOctal(header, 108, 8, 0L) // uid
        writeOctal(header, 116, 8, 0L) // gid
        writeOctal(header, 124, 12, size)
        writeOctal(header, 136, 12, lastModified / 1000)

        // Pre-fill checksum field with spaces (ASCII 32)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag

        // Magic: "ustar\0", version: "00"
        val magic = "ustar".toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(magic, 0, header, 257, magic.size)
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()

        // Calculate checksum
        var sum = 0
        for (b in header) sum += (b.toInt() and 0xFF)
        writeOctal(header, 148, 7, sum.toLong())
        header[155] = ' '.code.toByte()

        output.write(header)
    }

    private fun writeOctal(buf: ByteArray, offset: Int, length: Int, value: Long) {
        val s = java.lang.Long.toOctalString(value)
        val pad = length - 1 - s.length
        for (i in 0 until pad) {
            buf[offset + i] = '0'.code.toByte()
        }
        for (i in s.indices) {
            buf[offset + pad + i] = s[i].code.toByte()
        }
        buf[offset + length - 1] = 0.toByte()
    }
}
