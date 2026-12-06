package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

@Serializable
enum class ArtworkSlot(val label: String, val bundled: String? = null) {
    WELCOME("Приветствие /start", "TypographyBotLogo.png"),
    HOME("Возврат в главное меню"),
    SERVICES("Каталог услуг"),
    PRICES("Прайс типографии"),
    CALCULATOR("Калькулятор · выбор услуги", "TypographyBotLogo.png"),
    BADGES("Калькулятор · значки", "calc_badges.png"),
    DIGITAL_PRINT("Калькулятор · цифровая печать", "calc_digital_print.png"),
    CUTTING("Калькулятор · резка", "calc_cutting.png"),
    CUTTING_PRINT("Калькулятор · резка с печатью", "calc_cutting_print.png"),
    INFORMATION("Меню «Контакты и макеты»"),
    CONTACTS("Адреса и контакты"),
    FILES("Требования к макету"),
    AI("Вход в консультацию ИИ"),
    DESIGN("Вход в генерацию дизайна"),
    SUBMITTED("Заявка отправлена"),
    CONFIRMED("Заказ согласован"),
    PRODUCTION("Заказ в производстве"),
    READY("Заказ готов к выдаче"),
    COMPLETED("Заказ завершён"),
    CANCELLED("Заказ отменён");

    override fun toString() = label
}

internal data class TelegramPicture(val bytes: ByteArray, val filename: String)

internal class TelegramArtwork(private val directory: Path) {
    private val source = directory.resolve("telegram-images")

    fun picture(slot: ArtworkSlot, choice: String?): TelegramPicture? {
        if (choice == "") return null
        if (choice != null && isArtworkFile(choice)) {
            val file = source.resolve(choice)
            val bytes = runCatching { Files.readAllBytes(file) }.getOrNull()
            if (bytes != null && bytes.size in 1..4_000_000) return TelegramPicture(bytes, "typography.jpg")
        }
        val name = slot.bundled ?: return null
        return javaClass.getResourceAsStream("/img/$name")?.use { TelegramPicture(it.readBytes(), name) }
    }

    fun importImage(file: Path): String {
        require(Files.isRegularFile(file) && Files.size(file) in 1..20_000_000) { "Выберите PNG или JPEG размером до 20 МБ." }
        val image = requireNotNull(ImageIO.createImageInputStream(file.toFile())) { "Не удалось открыть изображение." }.use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull()
                ?: throw IllegalArgumentException("Выберите изображение в формате PNG или JPEG.")
            try {
                require(reader.formatName.lowercase() in setOf("png", "jpeg", "jpg")) { "Выберите PNG или JPEG." }
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                require(width > 0 && height > 0 && width.toLong() * height <= 25_000_000) {
                    "Допустимый размер изображения до 25 мегапикселей."
                }
                reader.read(0)
            } finally { reader.dispose() }
        }
        val ratio = minOf(1.0, 1600.0 / max(image.width, image.height))
        val width = (image.width * ratio).roundToInt().coerceAtLeast(1)
        val height = (image.height * ratio).roundToInt().coerceAtLeast(1)
        val frame = BufferedImage(max(width, height / 8 + 1), max(height, width / 8 + 1), BufferedImage.TYPE_INT_RGB)
        val graphics = frame.createGraphics()
        try {
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, frame.width, frame.height)
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            graphics.drawImage(image, (frame.width - width) / 2, (frame.height - height) / 2, width, height, null)
        } finally { graphics.dispose() }
        val bytes = ByteArrayOutputStream().use {
            check(ImageIO.write(frame, "jpg", it)) { "Не удалось подготовить изображение." }
            it.toByteArray()
        }
        val name = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) + ".jpg"
        val target = source.resolve(name)
        if (!Files.isRegularFile(target)) AppFiles.write(target, bytes)
        return name
    }
}

internal fun isArtworkFile(value: String) = value.matches(Regex("[a-f0-9]{64}\\.jpg"))
