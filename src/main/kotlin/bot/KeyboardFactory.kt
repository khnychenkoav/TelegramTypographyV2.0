package com.azarin.typography.bot

import com.github.kotlintelegrambot.entities.InlineKeyboardMarkup
import com.github.kotlintelegrambot.entities.keyboard.InlineKeyboardButton
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.desktop.OrderFlow
import com.azarin.typography.desktop.PickupBranchConfig
import com.azarin.typography.desktop.defaultPickupBranches
import com.azarin.typography.utils.TextProvider

class KeyboardFactory(
    private val textProvider: TextProvider,
    private val prices: PriceListProvider,
    private val hasFlows: Boolean,
    private val hasImages: Boolean,
    private val hasAi: Boolean,
    private val hasCustomPrices: Boolean = false,
    private val branches: List<PickupBranchConfig> = defaultPickupBranches()
) {

    companion object {
        const val START_CHAT_CALLBACK = "start_chat"
        const val AI_CONFIRM_PREFIX = "ai:send:"
        const val SUPPORT_CLOSE = "support:leave"
        const val MANAGER_OPEN_PREFIX = "manager:open:"
        const val MANAGER_CLOSE_PREFIX = "manager:close:"
        const val MANAGER_DESELECT = "manager:leave"
        const val ORDER_USE_USERNAME = "order:use-telegram"
        const val CALCULATE_ORDER_CALLBACK = "calculate_order"
        const val CONTACT_OPERATOR_CALLBACK = "contact_operator"

        const val CALC_PT_BADGE_CALLBACK = "calc_pt_badge"
        const val CALC_PT_DIGITAL_PRINTING_CALLBACK = "calc_pt_digital_printing"
        const val CALC_PT_CUTTING_CALLBACK = "calc_pt_cutting"
        const val CALC_PT_CUTTING_AND_PRINTING_CALLBACK = "calc_pt_cutting_and_printing"

        const val CALC_BADGE_TYPE_PREFIX = "calc_badge_type_"
        const val CALC_PAPER_TYPE_PREFIX = "calc_paper_type_"
        const val CALC_PRINT_SIDES_PREFIX = "calc_print_sides_"
        const val CALC_MATERIAL_CATEGORY_PREFIX = "calc_mat_cat_"
        const val CALC_MATERIAL_PREFIX = "calc_material_"
        const val CALC_PRINT_LAYERS_PREFIX = "calc_print_layers_"
        const val CALC_PT_AI_ESTIMATION_CALLBACK = "calc_pt_ai_estimation"

        const val BACK_TO_MAIN_MENU_CALLBACK = "back_to_main_menu"
        const val BACK_CALLBACK_PREFIX = "back_to_"
        const val DEST_CALC_START = "calc_start"
        const val DEST_CHOOSE_PAPER = "choose_paper"
        const val DEST_CHOOSE_SIDES = "choose_sides"
        const val DEST_CHOOSE_MATERIAL_CAT = "choose_material_cat"
        const val DEST_CHOOSE_MATERIAL = "choose_material"

        const val SEND_FILE_CALLBACK = "send_file"
        const val INFO_CALLBACK = "info"
        const val INFO_ADDRESSES_CALLBACK = "info_addresses"
        const val INFO_FILE_REQ_CALLBACK = "info_file_req"

        const val SUBMIT_ORDER_CALLBACK = "submit_order"

        const val ESCALATE_TO_LLM_CALLBACK = "escalate_to_llm"

        const val GENERATE_IMAGE_CALLBACK = "generate_image"

        const val IMAGE_GEN_RETRY_CALLBACK = "image_gen_retry"
        const val IMAGE_GEN_CREATE_ORDER_CALLBACK = "image_gen_create_order"
        const val IMAGE_GEN_SUBMIT_TO_OPERATOR_CALLBACK = "image_gen_submit"
        const val IMAGE_GEN_EDIT_ORDER_CALLBACK = "image_gen_edit"

    }


    fun buildMainMenu(): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        add(listOf(orderButton("Услуги и цены", "menu:shop"), orderButton("Мои заказы", "order:history:0")))
        add(listOf(orderButton("Консультация", "menu:talk"), orderButton("Контакты", INFO_CALLBACK)))
        add(listOf(orderButton("Настройки", "menu:settings")))
    })

    fun shopMenu() = InlineKeyboardMarkup.create(buttons = buildList {
        if (hasFlows) add(listOf(orderButton("Каталог услуг", "flow:menu")))
        add(listOf(orderButton("Рассчитать цену", CALCULATE_ORDER_CALLBACK), orderButton("Передать макет", SEND_FILE_CALLBACK)))
        if (hasImages) add(listOf(orderButton("Придумать дизайн", GENERATE_IMAGE_CALLBACK)))
        add(listOf(orderButton("‹ Главное меню", BACK_TO_MAIN_MENU_CALLBACK)))
    })

    fun consultationMenu() = InlineKeyboardMarkup.create(
        listOfNotNull(orderButton("Спросить ИИ", START_CHAT_CALLBACK).takeIf { hasAi },
            orderButton("Менеджер", CONTACT_OPERATOR_CALLBACK)),
        listOf(orderButton("‹ Главное меню", BACK_TO_MAIN_MENU_CALLBACK))
    )

    fun settingsMenu() = InlineKeyboardMarkup.create(
        listOf(orderButton("Изменить имя", "pref:name"), orderButton("Очистить контекст", "pref:clear")),
        listOf(orderButton("Согласие", PrivacyConsent.VIEW)),
        listOf(orderButton("‹ Главное меню", BACK_TO_MAIN_MENU_CALLBACK))
    )

    fun settingsBack() = InlineKeyboardMarkup.create(listOf(orderButton("‹ Настройки", "menu:settings")))

    fun confirmContextReset() = InlineKeyboardMarkup.create(
        listOf(orderButton("Очистить", "pref:clear:yes"), orderButton("Отмена", "menu:settings"))
    )

    fun aiChat(draftId: String? = null, revision: Boolean = false, cartCount: Int = 0): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        if (draftId != null) {
            add(listOf(InlineKeyboardButton.CallbackData(
                if (revision) "Подтвердить изменения" else "Отправить заявку менеджеру", "$AI_CONFIRM_PREFIX$draftId")))
            if (!revision) add(listOf(orderButton("➕ Добавить в корзину", "cart:add:$draftId")))
        }
        if (cartCount > 0) add(listOf(orderButton("🛒 Корзина ($cartCount)", "cart:show")))
        add(listOf(orderButton("Менеджер", CONTACT_OPERATOR_CALLBACK), orderButton("‹ Меню", "menu:home")))
    })

    fun aiQuote() = InlineKeyboardMarkup.create(
        listOf(orderButton("Согласен, оформить", "ai:quote:accept"), orderButton("Обсудить варианты", "ai:quote:options")),
        listOf(orderButton("Менеджер", CONTACT_OPERATOR_CALLBACK), orderButton("‹ Меню", "menu:home"))
    )

    fun quoteOptions(labels: List<Pair<String, String>>): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        labels.forEach { (label, id) -> add(listOf(orderButton("Выбрать: $label", "ai:option:$id"))) }
        add(listOf(orderButton("Менеджер", CONTACT_OPERATOR_CALLBACK), orderButton("‹ Меню", "menu:home")))
    })

    fun customerSupport(): InlineKeyboardMarkup = InlineKeyboardMarkup.create(
        listOf(InlineKeyboardButton.CallbackData("Мои заказы", "order:history:0"),
            InlineKeyboardButton.CallbackData("Завершить диалог", SUPPORT_CLOSE))
    )

    internal fun managerTicket(chatId: Long, token: String, record: WorkOrder): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        add(listOf(InlineKeyboardButton.CallbackData("Открыть диалог", "$MANAGER_OPEN_PREFIX$chatId:$token"),
            InlineKeyboardButton.CallbackData("Закрыть переписку", "$MANAGER_CLOSE_PREFIX$chatId:$token")))
        val quickRow = buildList {
            if (record.isOrder) add(orderButton("💰 Цена", "orders:estimate:${record.number}"))
            if (record.status == OrderStatus.NEW) add(orderButton("▶️ В работу", "orders:qstatus:${record.number}:IN_WORK"))
            if (!record.status.closed) add(orderButton("❌ Отменить", "orders:qstatus:${record.number}:CANCELLED"))
        }
        if (quickRow.isNotEmpty()) add(quickRow)
        add(listOf(orderButton("📋 Карточка ${record.code}", "orders:view:${record.number}"), orderButton("Очередь", "orders:list:0")))
    })

    fun managerSelection(client: Long, token: String): InlineKeyboardMarkup = InlineKeyboardMarkup.create(
        listOf(InlineKeyboardButton.CallbackData("Закрыть переписку с клиентом", "$MANAGER_CLOSE_PREFIX$client:$token")),
        listOf(InlineKeyboardButton.CallbackData("Снять выбор клиента", MANAGER_DESELECT))
    )

    fun orderContact(username: String?): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        if (username != null) add(listOf(InlineKeyboardButton.CallbackData("Мой Telegram $username", ORDER_USE_USERNAME)))
        add(listOf(InlineKeyboardButton.CallbackData("Отменить заявку", BACK_TO_MAIN_MENU_CALLBACK)))
    })

    fun pickupBranches(): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        branches.ifEmpty { defaultPickupBranches() }.chunked(2).forEach { row ->
            add(row.map { InlineKeyboardButton.CallbackData(it.label, "order:branch:${it.id}") })
        }
        add(listOf(InlineKeyboardButton.CallbackData("‹ Главное меню", BACK_TO_MAIN_MENU_CALLBACK)))
    })

    fun buildCalcProductTypeMenu(): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        add(listOf(orderButton("Значки", CALC_PT_BADGE_CALLBACK), orderButton("Цифровая печать", CALC_PT_DIGITAL_PRINTING_CALLBACK)))
        add(listOf(orderButton("Резка", CALC_PT_CUTTING_CALLBACK), orderButton("Резка и печать", CALC_PT_CUTTING_AND_PRINTING_CALLBACK)))
        if (hasCustomPrices) add(listOf(InlineKeyboardButton.CallbackData("Прайс типографии", "price:list:0")))
        if (hasAi) add(listOf(InlineKeyboardButton.CallbackData("Консультация по другой услуге", CALC_PT_AI_ESTIMATION_CALLBACK)))
        add(listOf(orderButton("‹ Услуги и цены", "menu:shop")))
    })

    fun buildCalcBadgeTypeMenu(): InlineKeyboardMarkup? {
        val badgeTypes = prices.products.badges.types?.keys ?: return null

        val buttons = badgeTypes.map { badgeTypeKey ->
            InlineKeyboardButton.CallbackData(
                text = badgeTypeKey,
                callbackData = "$CALC_BADGE_TYPE_PREFIX$badgeTypeKey"
            )
        }

        return InlineKeyboardMarkup.create(buttons.chunked(2) + listOf(listOf(backButton(DEST_CALC_START))))
    }

    fun buildCalcPaperTypeMenu(): InlineKeyboardMarkup? {
        val paperTypes = prices.products.digitalPrinting.paperType?.keys ?: return null
        val buttons = paperTypes.map { paperTypeKey ->
            InlineKeyboardButton.CallbackData(
                text = paperTypeKey,
                callbackData = "$CALC_PAPER_TYPE_PREFIX$paperTypeKey"
            )
        }
        return InlineKeyboardMarkup.create(buttons.chunked(2) + listOf(listOf(backButton(DEST_CALC_START))))
    }

    fun buildCalcPrintSidesMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "Односторонняя (4+0)",
                    callbackData = "${CALC_PRINT_SIDES_PREFIX}1"
                ),
                InlineKeyboardButton.CallbackData(
                    text = "Двухсторонняя (4+4)",
                    callbackData = "${CALC_PRINT_SIDES_PREFIX}2"
                )
            ),
            listOf(backButton(DEST_CHOOSE_PAPER))
        )
    }

    fun buildCalcMaterialCategoryMenu(): InlineKeyboardMarkup {
        val categoryNames = mapOf(
            "wood" to "Дерево, МДФ",
            "plastic" to "Пластик, Акрил",
            "composite" to "Композит",
            "film" to "Пленка",
            "magnetic" to "Магнитный винил",
            "foam" to "Вспененные материалы",
            "adhesive" to "Клеевые материалы"
        )

        val categories = listOf("wood", "plastic", "composite", "film", "magnetic", "foam", "adhesive")

        val buttons = categories.map { categoryKey ->
            InlineKeyboardButton.CallbackData(
                text = categoryNames[categoryKey] ?: categoryKey,
                callbackData = "$CALC_MATERIAL_CATEGORY_PREFIX$categoryKey"
            )
        }
        return InlineKeyboardMarkup.create(buttons.chunked(2) + listOf(listOf(backButton(DEST_CALC_START))))
    }

    fun buildCalcMaterialMenu(category: String, requestedPage: Int = 0): InlineKeyboardMarkup? {
        val materialsMap = when (category) {
            "wood" -> prices.materials.wood
            "plastic" -> prices.materials.plastic
            "composite" -> prices.materials.composite
            "film" -> prices.materials.film
            "magnetic" -> prices.materials.magnetic
            "foam" -> prices.materials.foam
            "adhesive" -> prices.materials.adhesive
            else -> return null
        }

        if (materialsMap.isEmpty()) {
            return null
        }

        val pages = materialsMap.keys.chunked(6)
        val page = requestedPage.coerceIn(pages.indices)
        val buttons = pages[page].map { materialKey ->
            InlineKeyboardButton.CallbackData(
                text = textProvider.get("material.$materialKey"),
                callbackData = "$CALC_MATERIAL_PREFIX$materialKey"
            )
        }
        val navigation = buildList {
            if (page > 0) add(orderButton("‹", "calc_mat_page:$category:${page - 1}"))
            add(backButton(DEST_CHOOSE_MATERIAL_CAT))
            if (page < pages.lastIndex) add(orderButton("›", "calc_mat_page:$category:${page + 1}"))
        }
        return InlineKeyboardMarkup.create(buttons.chunked(2) + listOf(navigation))
    }

    fun buildCalcPrintLayersMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.calc.layers_1"),
                    callbackData = "${CALC_PRINT_LAYERS_PREFIX}1"
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.calc.layers_2"),
                    callbackData = "${CALC_PRINT_LAYERS_PREFIX}2"
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.calc.layers_3"),
                    callbackData = "${CALC_PRINT_LAYERS_PREFIX}3"
                )
            ),
            listOf(backButton(DEST_CHOOSE_MATERIAL_CAT))
        )
    }

    fun buildBackToMainMenuKeyboard(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.back_to_main_menu"),
                    callbackData = BACK_TO_MAIN_MENU_CALLBACK
                )
            )
        )
    }

    fun buildInfoMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.info.addresses"),
                    callbackData = INFO_ADDRESSES_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.info.file_requirements"),
                    callbackData = INFO_FILE_REQ_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.back_to_main_menu"),
                    callbackData = BACK_TO_MAIN_MENU_CALLBACK
                )
            )
        )
    }

    fun buildPostCalculationMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "✅ Оформить заявку",
                    callbackData = SUBMIT_ORDER_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.back_to_main_menu"),
                    callbackData = BACK_TO_MAIN_MENU_CALLBACK
                )
            )
        )
    }

    private fun backButton(destination: String): InlineKeyboardButton.CallbackData {
        return InlineKeyboardButton.CallbackData(
            text = textProvider.get("button.back"),
            callbackData = "$BACK_CALLBACK_PREFIX$destination"
        )
    }

    fun buildAfterCannedResponseMenu(flow: OrderFlow? = null): InlineKeyboardMarkup = InlineKeyboardMarkup.create(buttons = buildList {
        if (flow != null) add(listOf(InlineKeyboardButton.CallbackData("Оформить заявку", "flow:open:${flow.id}")))
        if (hasAi) add(listOf(InlineKeyboardButton.CallbackData("Уточнить у ИИ", ESCALATE_TO_LLM_CALLBACK)))
        add(listOf(InlineKeyboardButton.CallbackData("Написать менеджеру", CONTACT_OPERATOR_CALLBACK)))
        add(listOf(InlineKeyboardButton.CallbackData("Главное меню", BACK_TO_MAIN_MENU_CALLBACK)))
    })

    fun buildAfterImageGenMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "✅ Отлично, оформляем!",
                    callbackData = IMAGE_GEN_CREATE_ORDER_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "🔄 Попробовать еще раз",
                    callbackData = IMAGE_GEN_RETRY_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.back_to_main_menu"),
                    callbackData = BACK_TO_MAIN_MENU_CALLBACK
                )
            )
        )
    }

    fun buildCreativeOrderConfirmationMenu(): InlineKeyboardMarkup {
        return InlineKeyboardMarkup.create(
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "✅ Да, отправить заявку оператору",
                    callbackData = IMAGE_GEN_SUBMIT_TO_OPERATOR_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = "✏️ Изменить параметры",
                    callbackData = IMAGE_GEN_EDIT_ORDER_CALLBACK
                )
            ),
            listOf(
                InlineKeyboardButton.CallbackData(
                    text = textProvider.get("button.back_to_main_menu"),
                    callbackData = BACK_TO_MAIN_MENU_CALLBACK
                )
            )
        )
    }

}
