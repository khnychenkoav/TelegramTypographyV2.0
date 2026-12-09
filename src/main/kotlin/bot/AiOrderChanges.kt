package com.azarin.typography.bot

import com.azarin.typography.desktop.TelegramAttachment
import com.azarin.typography.services.ModelRole
import com.github.kotlintelegrambot.Bot

private val editIntent = Regex("""(?iuU)\b(?:измен[иия]|исправ|поменя|обнов|замени|скорректир)\p{L}*.{0,55}(?:заказ|заявк|тираж|размер|материал|макет)""")
private val attachIntent = Regex("""(?iuU)\b(?:прикреп|прилож|добав|скин[ьу]|отправ|переда)\p{L}*.{0,55}(?:файл|фото|прототип|макет|картинк|изображени|эт[оу]|их|такие|вариант|менеджер|заказ|заявк)""")
private val production = Regex("""(?iuU)\b(?:печат(?:ь|и|ать|ай(?:те)?)|(?:напечат|распечат|отпечат|изготов|тираж|резк)\p{L}*)\b""")
private val forPrint = Regex("""(?iuU)\bдля\s+печати\b""")
private val designOnly = Regex("""(?iuU)\b(?:только|лишь)\s+(?:дизайн|макет|разработ)|без\s+печати|печатать\s+не\s+(?:надо|нужно)|не\s+нужна\s+печать""")
private val designing = Regex("""(?iu)макет|дизайн|прототип|эскиз|вариант""")
private val designService = Regex("""(?iuU)^\s*(?:(?:услуга\s+)?(?:разработ\p{L}*|отрисов\p{L}*|подготов\p{L}*)\s+(?:печатн\p{L}*\s+)?)?(?:макет|дизайн|эскиз|прототип)\p{L}*\b""")
internal val asksForDesign = Regex("""(?iuU)\b(?:сдела|разработ|созда|нарис|придума|подготов)\p{L}*\s+(?:мне\s+)?(?:макет|дизайн|эскиз)\p{L}*\b""")
private val prepareDesign = Regex("""(?iu)разработ|дизайн с нуля|оформление макета|создани\p{L}* макета|подготов\p{L}* макета""")
private val units = Regex("""(?iuU)(?<!\d)([1-9]\d{0,6})\s*(?:шт\b|штук|экз\p{L}*|комплект\p{L}*)""")
private val bareQuantity = Regex("""(?iuU)^\s*([1-9]\d{0,6})(?:\s*шт\.?)?[.!]?\s*$""")
private val namedQuantity = Regex("""(?iuU)\b(?:тираж|количество)\s*(?:на\s+|до\s+|[:—-]\s*)?([1-9]\d{0,6})\b""")
private val compares = Regex("""(?iu)сравн|вариант\p{L}*\s+(?:на|по)|(?:или|либо)\s+\d""")
private val dimensions = Regex("""(?iuU)\d+(?:[.,]\d+)?\s*(?:[×xх*]|\sна\s)\s*\d+(?:[.,]\d+)?|\b[аa][0-8]\b|стандартн\p{L}*\s+размер""")
private val sides = Regex("""(?iu)двусторон|двухсторон|односторон|с двух сторон|с одной стороны|с обеих сторон|4\s*[+/]\s*[04]|лицев\p{L}*.*оборот""", RegexOption.DOT_MATCHES_ALL)
private val stock = Regex("""(?iu)бумаг|картон|мелован|акрил|пвх|баннерн|самокле|винил|холст|пенокартон|\d{2,3}\s*г\s*/""")
private val quantityUnknown = Regex("""(?iu)(?:уточн|неизвест|не указ|по согласован|по запрос|пока нет)""")
private val genericProduct = Regex("""(?iuU)^\s*(?:изделие|изделия|продукт|продукция|товар|товары|услуга|услуги|печать|полиграфия|заказ|работа|вариант|материал)\s*$""")
private val productWord = Regex("""[\p{L}\p{N}]{3,}""")

private fun productNameMatches(value: String, candidate: String): Boolean {
    fun stems(text: String) = productWord.findAll(text.lowercase()).map { it.value.take(5) }.filter { it.length >= 3 }.toSet()
    val left = stems(value)
    val right = stems(candidate)
    return left.isNotEmpty() && right.isNotEmpty() && left.any { it in right }
}

internal enum class Product(val title: String, val aliases: String, val sizeHint: String? = null, val needsSides: Boolean = false) {
    CARDS("визиток", "визит(?:к|ок|оч)", "размер, например 90×50 мм", true),
    POSTERS("постеров", "постер|плакат", "формат, например А3 или 50×70 см"),
    POSTCARDS("открыток", "открытк|открыток", "формат, например А6", true),
    LEAFLETS("листовок", "листовк|листовок|флаер", "формат, например А5", true),
    BOOKLETS("буклетов", "буклет", "формат в развороте", true),
    STICKERS("наклеек", "наклейк|наклеек|стикер|этикет"),
    BANNERS("баннеров", "баннер"),
    BADGES("значков", "знач(?:к|ок)"),
    KEYRINGS("брелоков", "брел(?:ок|к)"),
    MENU("меню", "меню"),
    SIGNS("табличек", "таблич(?:к|ек)|шильд"),
    SHAPES("деталей", "детал[ьи]|заготов(?:к|ок)|бир(?:к|ок)"),
    BOXES("коробок", "короб(?:к|ок)|упаковк");

    val pattern = Regex(aliases, RegexOption.IGNORE_CASE)
    val amount = Regex("""(?iuU)(?<!\d)([1-9]\d{0,6})\s+(?:(?!руб|копе|дней|час|метр)[\p{L}-]+\s+){0,3}(?:$aliases)""")
}

internal val suppliedArtwork = Regex("""(?iu)(?:готов\p{L}*|уже есть)\s+(?:дизайн|макет)|(?:макет|дизайн)\s+(?:уже\s+готов|готов|у меня\s+(?:уже\s+)?есть)""")

internal fun sharesProduct(product: String, caption: String): Boolean =
    Product.entries.any { it.pattern.containsMatchIn(product) && it.pattern.containsMatchIn(caption) }

internal fun draftQuestion(draft: AiOrderDraft, customerTurns: List<String>, orderBrief: String? = null,
                           comparison: Boolean = false, knownProducts: List<String> = emptyList()): String? {
    val original = orderBrief.orEmpty()
    val recent = customerTurns.takeLast(24)
    val subject = "${draft.product}\n${draft.details}"
    val current = recent.map { turn -> Product.entries.firstOrNull { it.pattern.containsMatchIn(turn) } }
    val lastMention = current.indexOfLast { it != null }
    val product = Product.entries.firstOrNull { it.pattern.containsMatchIn(draft.product) }
        ?: current.getOrNull(lastMention)
        ?: Product.entries.firstOrNull { it.pattern.containsMatchIn(subject) }
    val start = if (product == null || lastMention < 0 || current[lastMention] != product) 0 else
        current.subList(0, lastMention).indexOfLast { it != null && it != product } + 1
    val project = recent.drop(start)
    val known = (listOf(original) + project).joinToString("\n")
    val onlyDesign = project.lastOrNull { designOnly.containsMatchIn(it) || production.containsMatchIn(it) }
        ?.let { designOnly.containsMatchIn(it) } == true
    val isPrint = !onlyDesign && production.containsMatchIn(forPrint.replace(known, ""))
    val designDraft = (designing.containsMatchIn(draft.quantity) || designService.containsMatchIn(draft.product)) &&
        !production.containsMatchIn(forPrint.replace(draft.product, ""))
    if (designDraft) {
        return when {
            onlyDesign -> null
            isPrint && (product?.sizeHint != null || known.contains("напечат", true)) ->
                "Для этого заказа нужен макет и печать. Давайте уточним параметры изготовления, чтобы включить обе услуги."
            isPrint -> "Для этого заказа нужны макет и изготовление. Давайте уточним параметры, чтобы включить обе услуги."
            else -> "Нужен только макет или ещё и печать? Если нужна печать, укажите тираж, если уже определились."
        }
    }
    if (onlyDesign) return "Правильно понял, что нужен только макет? Подтвердите, и соберу заявку на дизайн."
    val customProduct = knownProducts.any { productNameMatches(draft.product, it) }
    if (!customProduct && (draft.product.isBlank() || genericProduct.matches(draft.product.trim()))) {
        return "Уточните, пожалуйста, что именно нужно изготовить: этикетки, наклейки, упаковку, меню или другое? " +
            "Без конкретного изделия не смогу собрать корректную заявку."
    }
    val mentioned = current.any { it == product } ||
        Product.entries.any { it == product && it.pattern.containsMatchIn(known) }
    if (product != null && !mentioned) {
        return "Уточните, пожалуйста, что именно нужно изготовить: этикетки, наклейки, упаковку, меню или другое? " +
            "В переписке не было названия изделия, поэтому не буду подставлять его в заявку."
    }
    if (product == null && !customProduct) {
        return "Уточните, пожалуйста, что именно нужно изготовить: этикетки, наклейки, упаковку, меню или другое? " +
            "Без конкретного изделия не смогу собрать корректную заявку."
    }
    val supplied = project.indexOfLast(suppliedArtwork::containsMatchIn)
    if (asksForDesign.containsMatchIn(project.drop(supplied + 1).joinToString("\n")) && !prepareDesign.containsMatchIn(subject)) {
        return "Вы просили подготовить макет и изготовить тираж. Нужно учесть обе услуги в заявке."
    }
    if (quantityUnknown.containsMatchIn(draft.quantity)) return "Какой тираж или объём нужен для этой заявки?"
    val requestedQuantity = project.asReversed().firstNotNullOfOrNull {
        namedQuantity.find(it)?.groupValues?.get(1)
            ?: bareQuantity.matchEntire(it.trim())?.groupValues?.get(1)
            ?: units.find(it)?.groupValues?.get(1)
            ?: product?.amount?.find(it)?.groupValues?.get(1)
    }
    val orderedQuantity = units.find(draft.quantity)?.groupValues?.get(1) ?: bareQuantity.matchEntire(draft.quantity)?.groupValues?.get(1)
    val comparing = comparison && project.lastOrNull()?.let(compares::containsMatchIn) == true
    if (!comparing && requestedQuantity != null && orderedQuantity != null && requestedQuantity != orderedQuantity) {
        return "Вы указали $requestedQuantity шт., а в черновике получилось $orderedQuantity шт. Какой тираж оставить?"
    }
    if (requestedQuantity == null && units.find(original) == null)
        return "Какой тираж нужен для печати? Если пока выбираете, могу помочь сравнить варианты."
    val template = product?.takeIf { it.sizeHint != null } ?: return null
    val unknown = listOfNotNull(
        template.sizeHint.takeUnless { dimensions.containsMatchIn(known) },
        "печать с одной или двух сторон".takeIf { template.needsSides && !sides.containsMatchIn(known) },
        "материал".takeUnless { stock.containsMatchIn(known) }
    )
    return unknown.takeIf(List<String>::isNotEmpty)?.joinToString(", ", "Для печати осталось согласовать ", ". Что предпочтительнее?")
}

internal fun ResponseHandler.referenceFiles(chat: Long, since: Long) = attachments.recent(orders.scope, chat, since, 12)

internal fun ResponseHandler.resolveFiles(chat: Long, ids: List<Long>): List<TelegramAttachment> =
    ids.distinct().take(8).mapNotNull { attachments.find(orders.scope, chat, it) }

internal fun ResponseHandler.requestOrderRevision(bot: Bot, chat: Long, text: String, attached: WorkOrder?): Boolean {
    if (!editIntent.containsMatchIn(text) && !attachIntent.containsMatchIn(text)) return false
    val number = orderCode.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: editOrder[chat] ?: attached?.number
        ?: discussion.current(chat)?.number ?: orders.clientOrders(chat).firstOrNull { !it.status.closed }?.number ?: return false
    val order = orders.get(number)?.takeIf { it.client == chat } ?: return false
    if (attachIntent.containsMatchIn(text)) {
        val source = replyFile[chat]?.let { attachments.find(orders.scope, chat, it) } ?: run {
            val candidates = referenceFiles(chat, sessionManager.getSession(chat).contextClearedAt)
            candidates.firstOrNull { text.contains(it.name, ignoreCase = true) }
                ?: candidates.firstOrNull { it.kind == "Прототип" }
                ?: candidates.firstOrNull()
        }
        if (source != null && orders.attachFile(number, chat, source) != null) {
            val sent = inbox.file(bot, chat, source)
            if (inbox.post(bot, chat, "${order.code} · Клиент прикрепил ${source.kind.lowercase()} (${source.name})\n\n${orderAnchor(order)}")) {
                inbox.received(chat)
            }
            val suffix = if (sent) "" else " Файл доступен в панели, Telegram пока не доставил копию в приёмную."
            val buttons = if (support.isOpen(chat)) keyboardFactory.customerSupport() else keyboardFactory.aiChat()
            sendOrEditMessage(bot, chat, "Прикрепил «${source.name}» к заказу ${order.code} и отправил менеджеру.$suffix", buttons, editPrevious = false)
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
