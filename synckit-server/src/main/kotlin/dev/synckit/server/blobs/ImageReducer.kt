package dev.synckit.server.blobs

import dev.synckit.server.dsl.ImageReduction
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Scales and re-encodes JPEG and PNG files. Returns null whenever the original should be kept. */
object ImageReducer {
    /** Decoding allocates width x height x 4 bytes: refuse anything bigger than this (decompression bombs). */
    const val MAX_PIXELS = 48_000_000L

    init { System.setProperty("java.awt.headless", "true") }

    fun reduce(file: Path, mime: String, cfg: ImageReduction): ByteArray? = runCatching { doReduce(file, mime, cfg) }.getOrNull()

    private fun doReduce(file: Path, mime: String, cfg: ImageReduction): ByteArray? {
        if (mime !in cfg.types) return null
        val jpeg = mime == "image/jpeg"
        if (!jpeg && mime != "image/png") return null
        if (jpeg && exifRotated(file)) return null // ImageIO drops EXIF, which would leave the picture sideways

        val original = Files.size(file)
        ImageIO.createImageInputStream(file.toFile()).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PIXELS) return null
                val src = reader.read(0)
                val scale = minOf(1.0, cfg.maxEdgePx.toDouble() / maxOf(w, h))
                val img = if (scale < 1.0) scaled(src, maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), jpeg) else src
                val out = encode(img, jpeg, cfg.jpegQuality) ?: return null
                return if (out.size < original) out else null
            } finally {
                reader.dispose()
            }
        }
    }

    private fun scaled(src: BufferedImage, w: Int, h: Int, jpeg: Boolean): BufferedImage {
        val type = if (jpeg || !src.colorModel.hasAlpha()) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB
        val dst = BufferedImage(w, h, type)
        val g = dst.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return dst
    }

    private fun encode(img: BufferedImage, jpeg: Boolean, quality: Int): ByteArray? {
        val bos = ByteArrayOutputStream()
        val writer = ImageIO.getImageWritersByFormatName(if (jpeg) "jpeg" else "png").asSequence().firstOrNull() ?: return null
        try {
            val toWrite = if (jpeg && img.type != BufferedImage.TYPE_INT_RGB && img.type != BufferedImage.TYPE_3BYTE_BGR) {
                BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB).also { it.createGraphics().apply { drawImage(img, 0, 0, null); dispose() } }
            } else img
            ImageIO.createImageOutputStream(bos).use { out ->
                writer.output = out
                val param = writer.defaultWriteParam
                if (jpeg) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = quality / 100f
                }
                writer.write(null, IIOImage(toWrite, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return bos.toByteArray()
    }

    /** True when the JPEG has an EXIF Orientation other than 1 (or EXIF we cannot read). Only the first 64 KB is looked at. */
    internal fun exifRotated(file: Path): Boolean {
        val head = Files.newInputStream(file).use { it.readNBytes(65536) }
        if (head.size < 4 || head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return false
        var i = 2
        while (i + 4 <= head.size && head[i] == 0xFF.toByte()) {
            val marker = head[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) return false
            val len = ((head[i + 2].toInt() and 0xFF) shl 8) or (head[i + 3].toInt() and 0xFF)
            if (marker == 0xE1 && i + 10 <= head.size && String(head, i + 4, 4, Charsets.US_ASCII) == "Exif") {
                val seg = i + 10 // TIFF header
                if (seg + 8 > head.size) return true
                val le = head[seg] == 'I'.code.toByte()
                fun u16(o: Int) = if (le) (head[o].toInt() and 0xFF) or ((head[o + 1].toInt() and 0xFF) shl 8)
                    else ((head[o].toInt() and 0xFF) shl 8) or (head[o + 1].toInt() and 0xFF)
                fun u32(o: Int) = if (le) u16(o) or (u16(o + 2) shl 16) else (u16(o) shl 16) or u16(o + 2)
                val ifd = seg + u32(seg + 4)
                if (ifd < 0 || ifd + 2 > head.size) return true
                val n = u16(ifd)
                for (k in 0 until n) {
                    val e = ifd + 2 + k * 12
                    if (e + 12 > head.size) return true
                    if (u16(e) == 0x0112) return u16(e + 8) != 1
                }
                return false
            }
            i += 2 + len
        }
        return false
    }
}
