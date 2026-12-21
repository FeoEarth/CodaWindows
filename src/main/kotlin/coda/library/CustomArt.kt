// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

internal fun customArt(file: Path, directory: Path): String {
    require(Files.size(file) in 1..20_000_000) { "封面文件不能超过 20 MB" }
    val image = ImageIO.createImageInputStream(file.toFile()).use { input ->
        val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: error("不支持的图片格式")
        try {
            reader.input = input
            require(reader.getWidth(0).toLong() * reader.getHeight(0) in 1..24_000_000L) { "图片尺寸过大" }
            reader.read(0)
        } finally { reader.dispose() }
    }
    val side = minOf(image.width, image.height)
    val x = (image.width - side) / 2
    val y = (image.height - side) / 2
    val size = side.coerceAtMost(1024)
    val cover = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    val g = cover.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(image, 0, 0, size, size, x, y, x + side, y + side, null)
    } finally { g.dispose() }
    val out = ByteArrayOutputStream()
    check(ImageIO.write(cover, "jpg", out))
    val dest = directory.resolve("user-${uuid()}.jpg")
    dest.atomicWrite(out.toByteArray())
    return dest.toString()
}
