package dev.local.androidreader

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

/**
 * Writes small RAR archives by hand, with their files stored uncompressed, so that the RAR
 * readers can be tested without a copy of the (proprietary) RAR program.
 */
object TestRars {
  private fun crc32(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

  private fun ByteArrayOutputStream.le(value: Long, bytes: Int) = repeat(bytes) { write((value shr (8 * it)).toInt() and 0xff) }

  /**
   * The older format (RAR 1.5 to 4). [damage] spoils one entry's checksum; [solid] marks the
   * archive as one whose files can only be unpacked in sequence.
   */
  fun rar4(file: File, entries: Map<String, ByteArray>, damage: String? = null, solid: Boolean = false): File {
    val out = ByteArrayOutputStream()
    fun block(type: Int, flags: Int, body: ByteArray) {
      val header = ByteArrayOutputStream()
      header.write(type)
      header.le(flags.toLong(), 2)
      header.le(7L + body.size, 2)
      header.write(body)
      val bytes = header.toByteArray()
      out.le(crc32(bytes) and 0xffff, 2)
      out.write(bytes)
    }
    out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x00))
    block(0x73, if (solid) 0x0008 else 0, ByteArray(6))
    var first = true
    for ((name, data) in entries) {
      val body = ByteArrayOutputStream()
      body.le(data.size.toLong(), 4) // packed size
      body.le(data.size.toLong(), 4) // unpacked size
      body.write(3) // made on Unix
      body.le(crc32(data) xor (if (name == damage) 1 else 0), 4)
      body.le(0x5b7c0000, 4) // a date
      body.write(20) // version needed
      body.write(0x30) // stored, not compressed
      body.le(name.toByteArray().size.toLong(), 2)
      body.le(0x81a4, 4) // a regular file
      body.write(name.toByteArray())
      block(0x74, if (solid && !first) 0x8010 else 0x8000, body.toByteArray())
      out.write(data)
      first = false
    }
    block(0x7b, 0x4000, ByteArray(0))
    return file.apply { writeBytes(out.toByteArray()) }
  }

  /** The current format (RAR 5). Numbers are stored seven bits at a time. */
  fun rar5(file: File, entries: Map<String, ByteArray>, damage: String? = null, solid: Boolean = false): File {
    val out = ByteArrayOutputStream()
    fun number(value: Long): ByteArray {
      val bytes = ByteArrayOutputStream()
      var rest = value
      do {
        val low = (rest and 0x7f).toInt()
        rest = rest ushr 7
        bytes.write(if (rest != 0L) low or 0x80 else low)
      } while (rest != 0L)
      return bytes.toByteArray()
    }
    fun block(type: Long, dataSize: Long?, body: ByteArray) {
      val header = ByteArrayOutputStream()
      header.write(number(type))
      header.write(number(if (dataSize != null) 2 else 0)) // "a data area follows"
      if (dataSize != null) header.write(number(dataSize))
      header.write(body)
      val sized = number(header.size().toLong()) + header.toByteArray()
      out.le(crc32(sized), 4)
      out.write(sized)
    }
    out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00))
    block(1, null, number(if (solid) 4 else 0))
    var first = true
    for ((name, data) in entries) {
      val body = ByteArrayOutputStream()
      body.write(number(4)) // "a checksum of the contents is given"
      body.write(number(data.size.toLong()))
      body.write(number(0x81a4)) // a regular file
      body.le(crc32(data) xor (if (name == damage) 1 else 0), 4)
      body.write(number(if (solid && !first) 0x40 else 0)) // stored, not compressed
      body.write(number(1)) // made on Unix
      body.write(number(name.toByteArray().size.toLong()))
      body.write(name.toByteArray())
      block(2, data.size.toLong(), body.toByteArray())
      out.write(data)
      first = false
    }
    block(5, null, number(0))
    return file.apply { writeBytes(out.toByteArray()) }
  }
}
