package com.azarin.typography.bot

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.azarin.typography.calculation.models.CalculationResult
import com.azarin.typography.state.CalculationData
import com.azarin.typography.state.UserMode
import com.azarin.typography.desktop.ArtworkSlot
import com.azarin.typography.desktop.parsePrintDimensions
import com.azarin.typography.desktop.Metric
import java.text.DecimalFormat

internal fun ResponseHandler.startCalculation(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)

    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.CALC_AWAITING_PRODUCT_TYPE,
        currentCalculation = CalculationData(), quotedTotal = null
    ))

    sendPhotoMessage(
        bot = bot,
        chatId = chatId,
        artworkSlot = ArtworkSlot.CALCULATOR,
        text = textProvider.get("calc.prompt.choose_product"),
        replyMarkup = keyboardFactory.buildCalcProductTypeMenu()
    )
}

internal fun ResponseHandler.handleProductTypeSelected(bot: Bot, chatId: Long, productType: String) {
    val session = sessionManager.getSession(chatId)
    val calculationData = session.currentCalculation ?: run {
        logger.error("currentCalculation is null for chat $chatId, aborting.")
        return
    }

    calculationData.productType = productType

    val artworkSlot: ArtworkSlot
    val text: String
    val keyboard: InlineKeyboardMarkup?

    when (productType) {
        "badge" -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_BADGE_TYPE))
            artworkSlot = ArtworkSlot.BADGES
            text = textProvider.get("calc.prompt.choose_badge_type")
            keyboard = keyboardFactory.buildCalcBadgeTypeMenu()
        }
        "digital_printing" -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PAPER_TYPE))
            artworkSlot = ArtworkSlot.DIGITAL_PRINT
            text = textProvider.get("calc.prompt.choose_paper_type")
            keyboard = keyboardFactory.buildCalcPaperTypeMenu()
        }
        "cutting" -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
            artworkSlot = ArtworkSlot.CUTTING
            text = textProvider.get("calc.prompt.choose_material_category")
            keyboard = keyboardFactory.buildCalcMaterialCategoryMenu()
        }
        "cutting_and_printing" -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
            artworkSlot = ArtworkSlot.CUTTING_PRINT
            text = textProvider.get("calc.prompt.choose_material_category")
            keyboard = keyboardFactory.buildCalcMaterialCategoryMenu()
        }
        else -> {
            logger.error("Неизвестный тип продукта: $productType")
            sendOrEditMessage(bot, chatId, "Произошла ошибка, неизвестный тип продукта.", null, editPrevious = false)
            return
        }
    }
    sendPhotoMessage(
        bot = bot,
        chatId = chatId,
        artworkSlot = artworkSlot,
        text = text,
        replyMarkup = keyboard
    )
}

internal fun ResponseHandler.handleBadgeTypeSelected(bot: Bot, chatId: Long, badgeType: String) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return

    val parts = badgeType.split('_')
    if (parts.size == 2) {
        calcData.shape = parts[0]
        calcData.size = parts[1]
    } else {
        logger.error("Некорректный формат badgeType: $badgeType")
        sendOrEditMessage(bot, chatId, "Ошибка: неверный формат типа значка. Начните заново.", null, editPrevious = false)
        startCalculation(bot, chatId)
        return
    }

    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
}

internal fun ResponseHandler.handlePaperTypeSelected(bot: Bot, chatId: Long, paperType: String) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return

    calcData.material = paperType

    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PRINT_SIDES))
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_print_sides"), keyboardFactory.buildCalcPrintSidesMenu())
}

internal fun ResponseHandler.handlePrintSidesSelected(bot: Bot, chatId: Long, sides: Int) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return

    calcData.printingSides = sides

    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
}

internal fun ResponseHandler.handleQuantitySelected(bot: Bot, chatId: Long, text: String) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return

    val quantity = text.toIntOrNull()
    if (quantity == null || quantity <= 0) {
        sendOrEditMessage(bot, chatId, textProvider.get("calc.error.invalid_number"), null, editPrevious = false)
        return
    }

    calcData.quantity = quantity

    finishCalculation(bot, chatId)
}

internal fun ResponseHandler.handleMaterialCategorySelected(bot: Bot, chatId: Long, category: String) {
    val session = sessionManager.getSession(chatId)
    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_AND_THICKNESS))

    val keyboard = keyboardFactory.buildCalcMaterialMenu(category)
    if (keyboard == null) {
        logger.error("Не удалось создать клавиатуру для категории материалов '$category' или в ней нет материалов.")
        sendOrEditMessage(bot, chatId, "В категории '$category' не найдено материалов для расчета. Пожалуйста, выберите другую категорию.", keyboardFactory.buildCalcMaterialCategoryMenu())
        return
    }
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_material"), keyboard)

}

internal fun ResponseHandler.handleMaterialSelected(bot: Bot, chatId: Long, materialKey: String) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return
    calcData.originalMaterialKey = materialKey

    val regex = """^([a-z_]+)_(\d+(\.\d+)?)mm$""".toRegex()
    val matchResult = regex.find(materialKey)

    if (matchResult != null) {
        val (materialName, thicknessString) = matchResult.destructured
        calcData.material = materialName
        calcData.thicknessMm = thicknessString.toDoubleOrNull()
    } else {
        calcData.material = materialKey
        calcData.thicknessMm = null
    }

    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_DIMENSIONS))
    val materialDisplayName = textProvider.get("material.$materialKey")
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_dimensions", materialDisplayName), null)
}

internal fun ResponseHandler.handleDimensionsSelected(bot: Bot, chatId: Long, text: String) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return

    val dimensions = parsePrintDimensions(text, defaultMillimetres = false)
    if (dimensions == null) {
        sendOrEditMessage(bot, chatId, textProvider.get("calc.error.invalid_dimensions"), null, editPrevious = false)
        return
    }
    calcData.widthCm = dimensions.widthMm?.div(10)
    calcData.heightCm = dimensions.heightMm?.div(10)
    calcData.diameterCm = dimensions.diameterMm?.div(10)

    if (calcData.productType == "cutting_and_printing") {
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PRINT_LAYERS))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.choose_print_layers"), keyboardFactory.buildCalcPrintLayersMenu(), editPrevious = false)
    } else {
        sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
        sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null, editPrevious = false)
    }
}

internal fun ResponseHandler.handlePrintLayersSelected(bot: Bot, chatId: Long, layers: Int) {
    val session = sessionManager.getSession(chatId)
    val calcData = session.currentCalculation ?: return
    calcData.printingLayers = layers

    sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_QUANTITY))
    sendOrEditMessage(bot, chatId, textProvider.get("calc.prompt.enter_quantity"), null)
}

private fun ResponseHandler.finishCalculation(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)
    val params = session.currentCalculation?.toOrderParameters() ?: return
    val result = calculatorService.calculate(params)
    val success = result.items.isNotEmpty() && result.finalTotalPrice.isFinite()
    if (success) metrics.add(Metric.QUOTES)
    sessionManager.updateSession(chatId, session.copy(
        mode = UserMode.MAIN_MENU, currentCalculation = session.currentCalculation.takeIf { success },
        quotedTotal = result.finalTotalPrice.takeIf { success }
    ))
    val text = if (success) formatCalculationResult(result)
        else "Не удалось рассчитать стоимость.\n\n${result.comments.joinToString("\n")}"
    sendOrEditMessage(bot, chatId, text,
        if (success) keyboardFactory.buildPostCalculationMenu() else keyboardFactory.buildBackToMainMenuKeyboard(),
        markdown = false)
}

private fun ResponseHandler.formatCalculationResult(result: CalculationResult): String {
    val formatter = DecimalFormat("#,##0.00")
    val builder = StringBuilder()

    if (result.items.isNotEmpty()) {
        builder.append("Детализация:\n")
        result.items.forEach { item ->
            val price = item.workPrice + item.materialPrice
            if (price > 0) {
                val escapedDescription = item.description
                builder.append("• ${escapedDescription}: ${formatter.format(price)} ₽\n")
            }
        }
        builder.append("\n")
    }

    if (result.comments.any { it.isNotEmpty() }) {
        builder.append("Комментарии:\n")
        result.comments.forEach { comment ->
            val escapedComment = comment
            builder.append("- $escapedComment\n")
        }
        builder.append("\n")
    }

    builder.append("------------------------------\n")
    builder.append("Итоговая стоимость: ${formatter.format(result.finalTotalPrice)} ₽")

    return builder.toString()
}

internal fun ResponseHandler.handleBackNavigation(bot: Bot, chatId: Long, destination: String) {
    val session = sessionManager.getSession(chatId)
    when (destination) {
        KeyboardFactory.DEST_CALC_START -> {
            startCalculation(bot, chatId)
        }
        KeyboardFactory.DEST_CHOOSE_PAPER -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_PAPER_TYPE))
            sendOrEditMessage(
                bot = bot,
                chatId = chatId,
                text = textProvider.get("calc.prompt.choose_paper_type"),
                replyMarkup = keyboardFactory.buildCalcPaperTypeMenu()
            )
        }
        KeyboardFactory.DEST_CHOOSE_MATERIAL_CAT -> {
            sessionManager.updateSession(chatId, session.copy(mode = UserMode.CALC_AWAITING_MATERIAL_CATEGORY))
            sendOrEditMessage(
                bot = bot,
                chatId = chatId,
                text = textProvider.get("calc.prompt.choose_material_category"),
                replyMarkup = keyboardFactory.buildCalcMaterialCategoryMenu()
            )
        }
        else -> {
            logger.warn("Неизвестное направление для возврата: $destination")
            showMainMenu(bot, chatId)
        }
    }
}

internal fun ResponseHandler.handleSubmitOrder(bot: Bot, chatId: Long) {
    val session = sessionManager.getSession(chatId)
    if (session.quotedTotal == null) return
    val params = session.currentCalculation?.toOrderParameters() ?: return
    val result = calculatorService.calculate(params)
    beginOrder(bot, chatId, PendingOrder("Новая заявка по расчёту\n\n${formatCalculationResult(result)}"))
}
