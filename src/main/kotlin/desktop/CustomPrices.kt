package com.azarin.typography.desktop

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

@Serializable
enum class PriceUnit(val label: String, val quantityHint: String) {
    PIECE("шт.", "Сколько штук нужно?"), SHEET("лист", "Сколько листов нужно?"),
    SET("комплект", "Сколько комплектов нужно?"), SQUARE_METER("м²", "Какая площадь в м²?"),
    LINEAR_METER("пог. м", "Какая длина в погонных метрах?"), ORDER("за заказ", "");

    override fun toString() = label
    val isWhole get() = this == PIECE || this == SHEET || this == SET
}

@Serializable
data class CustomPriceUnit(val name: String, val whole: Boolean = false) {
    fun validate() {
        require(name.trim() == name && name.isNotBlank() && name.length <= 24 && name.none(Char::isISOControl)) {
            "Введите название единицы до 24 символов."
        }
        require(PriceUnit.entries.none { it.label.equals(name, true) }) { "Такая единица уже есть в списке." }
    }
}

@Serializable
data class CustomPriceItem(
    val name: String,
    val unit: PriceUnit,
    val price: String,
    val description: String = "",
    val id: String = UUID.randomUUID().toString().take(12),
    val customUnit: CustomPriceUnit? = null
) {
    val unitLabel get() = customUnit?.name ?: unit.label
    val isFixed get() = customUnit == null && unit == PriceUnit.ORDER
    val isWhole get() = customUnit?.whole ?: unit.isWhole
    val quantityHint get() = customUnit?.let { "Введите количество в единицах «${it.name}»." } ?: unit.quantityHint

    fun validate() {
        customUnit?.validate()
        require(name.length in 1..48 && name.isNotBlank()) { "Введите название позиции до 48 символов." }
        require(description.length <= 500) { "Описание должно быть до 500 символов." }
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,20}"))) { "Неверный код позиции." }
        require(decimal(price)?.let { it.signum() > 0 && it <= BigDecimal("1000000000") && it.scale() in 0..2 } == true) {
            "Введите положительную цену до 1 000 000 000 ₽ с точностью до двух знаков."
        }
    }

    fun quantity(value: String): BigDecimal? = decimal(value)?.takeIf {
        it.signum() > 0 && it <= BigDecimal("1000000") && (if (isWhole) it.stripTrailingZeros().scale() <= 0 else it.scale() in 0..3)
    }

    fun amount(quantity: BigDecimal): BigDecimal =
        requireNotNull(decimal(price)).multiply(quantity).setScale(2, RoundingMode.HALF_UP)

    fun quote(quantity: BigDecimal): String {
        val total = amount(quantity)
        val count = if (isFixed) "" else "${quantity.stripTrailingZeros().toPlainString()} ${unitLabel} × $price ₽\n"
        return listOf(name, description, "${count}Предварительная стоимость: ${total.toPlainString().replace('.', ',')} ₽")
            .filter(String::isNotBlank).joinToString("\n\n")
    }

    private fun decimal(value: String) = value.trim().takeIf { it.matches(Regex("[0-9]{1,12}([,.][0-9]{1,6})?")) }
        ?.replace(',', '.')?.toBigDecimalOrNull()
}
