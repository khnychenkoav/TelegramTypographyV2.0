package com.azarin.typography.bot

import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.services.ModelRole
import com.github.kotlintelegrambot.Bot

private val editIntent = Regex("""(?iuU)\b(?:измен[иия]|исправ|поменя|обнов|замени|скорректир)\p{L}*.{0,55}(?:заказ|заявк|тираж|размер|материал|макет)""")
private val attachIntent = Regex("""(?iuU)\b(?:прикреп|прилож|добав)\p{L}*.{0,50}(?:файл|фото|прототип|макет|картинк|изображени|эт[оу])""")
private val businessCards = Regex("""(?iu)визит(?:к|ок|оч)""")
private val printWork = Regex("""(?iuU)\b(?:печат|напечат|распечат|изготов)\p{L}*""")
private val designOnly = Regex("""(?iuU)\b(?:только|лишь)\s+(?:дизайн|макет|разработ)|без\s+печати|печатать\s+не\s+(?:надо|нужно)""")
private val designQuantity = Regex("""(?iu)макет|вариант|дизайн""")
private val units = Regex("""(?iuU)\d[\d ]*\s*(?:шт\b|штук|экз|визит)""")
private val dimensions = Regex("""(?iu)\d{2,3}\s*[×xх*]\s*\d{2,3}|(?:стандартн\p{L}*\s+размер)""")
private val sides = Regex("""(?iu)двусторон|двухсторон|односторон|с двух сторон|с одной стороны|лицев\p{L}*.*оборот""", RegexOption.DOT_MATCHES_ALL)
private val stock = Regex("""(?iu)бумаг|картон|мелован|\d{2,3}\s*г\s*/""")

private val a3 = Regex("""(?iuU)\b[аa][3з]\b""")
private val monochrome = Regex("""(?iu)ч[её]рно[\s-]*бел|ч\s*/\s*б""")
private val poster = Regex("""(?iu)постер|плакат""")
private val suppliedArtwork = Regex("""(?iu)(?:готов\p{L}*|уже есть)\s+(?:дизайн|макет)""")
private val posterAmount = Regex("""(?iuU)\b(\d{1,5}|тысяч[ауие])\s*(?:шт\.?\s*)?(?:постер|плакат)""")

internal fun posterRequest(text: String, recent: List<String>): Pair<String, Int>? {
    val continuation = suppliedArtwork.containsMatchIn(text) && !poster.containsMatchIn(text)
    val source = if (continuation) recent.lastOrNull { poster.containsMatchIn(it) && suppliedArtwork.containsMatchIn(it) } ?: return null else text
    if (!Regex("""(?iu)оформ|заявк|закаж""").containsMatchIn(source) || !suppliedArtwork.containsMatchIn(source) ||
        !a3.containsMatchIn(source) || !monochrome.containsMatchIn(source) ||
        !Regex("""(?iu)деш[её]в|прост|недорог|эконом""").containsMatchIn(source)) return null
    val quantity = posterAmount.find(source)?.groupValues?.get(1) ?: return null
    val count = if (quantity.startsWith("тысяч", true)) 1000 else quantity.toIntOrNull() ?: return null
    if (count !in 1..100_000) return null
    return "Печать чёрно-белых постеров А3" to count
}

internal fun sharesProduct(product: String, caption: String): Boolean =
    listOf("визит", "постер", "наклей", "буклет", "листов", "открыт", "баннер", "значк", "плакат", "меню")
        .any { product.contains(it, true) && caption.contains(it, true) }

internal fun draftQuestion(draft: AiOrderDraft, customerTurns: List<String>, orderBrief: String? = null): String? {
    val facts = customerTurns.takeLast(16).joinToString("\n")
    val subject = "${draft.product}\n${draft.details}"
    if (!businessCards.containsMatchIn(subject)) return null
    val original = orderBrief.orEmpty()
    val isPrint = printWork.containsMatchIn("$facts\n$original")
    val onlyDesign = designOnly.containsMatchIn(facts)
    if (designQuantity.containsMatchIn(draft.quantity) || draft.product.contains("макет", true) && !printWork.containsMatchIn(draft.product)) {
        return when {
            onlyDesign && !isPrint -> null
            isPrint -> "Уточним заявку на макет и печать визиток. Какой тираж нужен? Могу предложить стандарт 90×50 мм."
            else -> "Для визиток нужен только макет или ещё и печать? Если нужна печать, подскажите тираж."
        }
    }
    if (onlyDesign && !isPrint) return "Правильно понял, что нужен только макет визиток? Печать могу добавить отдельно, если потребуется."
    val known = "$facts\n$original"
    if (!units.containsMatchIn(known) && !Regex("""(?m)^\s*\d{1,5}\s*$""").containsMatchIn(known)) {
        return "Какой тираж визиток нужен? Могу предложить 100 или 200 штук как отправную точку."
    }
    val unknown = listOfNotNull(
        "размер (предлагаю 90×50 мм)".takeUnless { dimensions.containsMatchIn(known) },
        "печать с одной или двух сторон".takeUnless { sides.containsMatchIn(known) },
        "бумагу (могу предложить мелованную 300 г/м²)".takeUnless { stock.containsMatchIn(known) }
    )
    return unknown.takeIf(List<String>::isNotEmpty)?.joinToString(", ", "Для печати визиток осталось согласовать: ", ". Подойдут эти параметры?")
}

internal fun ResponseHandler.referenceFiles(chat: Long, since: Long) = attachments.recent(orders.scope, chat, since, 12)

internal fun ResponseHandler.resolveFiles(chat: Long, ids: List<Long>): List<TelegramAttachment> =
    ids.distinct().take(8).mapNotNull { attachments.find(orders.scope, chat, it) }

internal fun ResponseHandler.requestOrderRevision(bot: Bot, chat: Long, text: String, attached: WorkOrder?): Boolean {
    if (!editIntent.containsMatchIn(text) && !attachIntent.containsMatchIn(text)) return false
    val number = orderCode.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: editOrder[chat] ?: attached?.number
        ?: discussion.current(chat)?.number ?: return false
    val order = orders.get(number)?.takeIf { it.client == chat } ?: return false
    if (attachIntent.containsMatchIn(text)) {
        val source = replyFile[chat]?.let { attachments.find(orders.scope, chat, it) } ?: run {
            val candidates = referenceFiles(chat, sessionManager.getSession(chat).contextClearedAt)
            candidates.firstOrNull { text.contains(it.name, ignoreCase = true) }
                ?: candidates.firstOrNull { it.kind == "Прототип" && text.contains("последн", true) && text.contains("прототип", true) }
        }
        if (source != null && orders.attachFile(number, chat, source) != null) {
            val sent = inbox.file(bot, chat, source)
            if (inbox.post(bot, chat, "${order.code} · Клиент прикрепил ${source.name}\n\n${orderAnchor(order)}")) {
                inbox.received(chat)
            }
            val suffix = if (sent) "" else " Файл доступен в панели, Telegram пока не доставил копию в приёмную."
            val buttons = if (support.isOpen(chat)) keyboardFactory.customerSupport() else keyboardFactory.aiChat()
            sendOrEditMessage(bot, chat, "Прикрепил «${source.name}» к ${order.code}.$suffix", buttons, editPrevious = false)
            return true
        }
        if (!editIntent.containsMatchIn(text)) {
            sendOrEditMessage(bot, chat, "Ответьте на нужное фото или файл сообщением «Прикрепи к ${order.code}». Так я выберу именно его.",
                keyboardFactory.customerSupport(), editPrevious = false)
            return true
        }
    }
    if (!startOrderRevision(bot, chat, number, promptOnly = false)) return true
    requestAi(bot, chat, text, ModelRole.SMART)
    return true
}

internal fun ResponseHandler.startOrderRevision(bot: Bot, chat: Long, number: Long, promptOnly: Boolean = true): Boolean {
    val order = orders.get(number)?.takeIf { it.client == chat } ?: return false
    if (!order.customerCanEdit || models.select(ModelRole.SMART) == null) {
        sendOrEditMessage(bot, chat, "Изменения по ${order.code} лучше согласовать с менеджером. Откройте «Мои заказы» и нажмите «Обсудить с менеджером».",
            keyboardFactory.buildMainMenu(), editPrevious = false)
        return false
    }
    editOrder[chat] = number
    pendingOrders.forget(chat)
    if (promptOnly) {
        aiDrafts.forget(chat)
        sendOrEditMessage(bot, chat, "Что изменить в ${order.code}? Напишите только изменения, остальные параметры сохраню.",
            keyboardFactory.aiChat(), editPrevious = false)
    }
    return true
}
