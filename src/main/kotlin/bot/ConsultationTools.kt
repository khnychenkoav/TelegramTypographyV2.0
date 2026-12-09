package com.azarin.typography.bot

import com.azarin.typography.services.ToolSpec
import kotlinx.serialization.json.*

private fun pricingItemSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    putJsonObject("properties") {
        putJsonObject("type") {
            put("type", "string")
            put("description", "Тип: digital_printing (листовки/визитки/плакаты/буклеты), badge (ТОЛЬКО металлические значки — НИКОГДА не для наклеек!), cutting, cutting_and_printing, material_check (наклейки/плёнка/материал в м²), custom, scenario")
        }
        putJsonObject("code") { put("type", "string"); put("description", "Точный код материала/позиции из прайса") }
        putJsonObject("quantity") { put("type", "string"); put("description", "Тираж (число строкой, например \"500\")") }
        putJsonObject("sides") { put("type", "integer"); put("description", "Число сторон печати: 1 или 2") }
        putJsonObject("width_mm") { put("type", "number"); put("description", "Ширина в мм") }
        putJsonObject("height_mm") { put("type", "number"); put("description", "Высота в мм") }
        putJsonObject("diameter_mm") { put("type", "number"); put("description", "Диаметр в мм (для круглых изделий)") }
        putJsonObject("layers") { put("type", "integer"); put("description", "Слои печати (для резки с печатью)") }
    }
    putJsonArray("required") { add("type"); add("code"); add("quantity") }
}

private fun cartEntrySchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("additionalProperties", false)
    putJsonObject("properties") {
        putJsonObject("product") { put("type", "string"); put("description", "Название изделия") }
        putJsonObject("quantity") { put("type", "string"); put("description", "Тираж, например «500 шт.»") }
        putJsonObject("details") { put("type", "string"); put("description", "Формат, материал, стороны печати") }
        putJsonObject("pricing_items") {
            put("type", "array")
            put("description", "Позиции прайса для точного расчёта этой строки корзины")
            put("items", pricingItemSchema())
        }
    }
    putJsonArray("required") { add("product"); add("quantity") }
}

internal fun consultationTools(canGenerateImages: Boolean): List<ToolSpec> = buildList {
    add(ToolSpec(
        name = "calculate_price",
        description = "Рассчитать точную стоимость одной или нескольких позиций по прайсу за один вызов. " +
            "Передавайте сразу весь список items. Для digital_printing готовых изделий (листовки, визитки, открытки, постеры) ОБЯЗАТЕЛЬНО указывайте width_mm и height_mm в мм и точный код бумаги из прайса (не название изделия!). " +
            "ВНИМАНИЕ: badge — ТОЛЬКО металлические значки; для круглых наклеек/стикеров используйте material_check (плёнка) или cutting_and_printing, но не badge.",
        parameters = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("items") {
                    put("type", "array")
                    put("description", "Список позиций для расчёта по кодам из прайса")
                    put("items", pricingItemSchema())
                }
            }
            putJsonArray("required") { add("items") }
        }
    ))
    add(ToolSpec(
        name = "get_cart",
        description = "Получить текущую корзину клиента со всеми позициями и предварительным итогом.",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("format") { put("type", "string"); put("description", "Формат вывода: summary") }
            }
        }
    ))
    add(ToolSpec(
        name = "update_cart",
        description = "Изменить корзину клиента: добавить одну или сразу несколько позиций (action=add с массивом items или полями product/quantity), заменить позицию 1..N (replace), удалить (remove) или очистить (clear).",
        parameters = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("action") { put("type", "string"); put("description", "add | replace | remove | clear") }
                putJsonObject("index") { put("type", "integer"); put("description", "Номер позиции 1..N для replace или remove") }
                putJsonObject("items") {
                    put("type", "array")
                    put("description", "Для добавления сразу нескольких позиций одним вызовом (action=add)")
                    put("items", cartEntrySchema())
                }
                putJsonObject("product") { put("type", "string"); put("description", "Название изделия (для одиночного add/replace)") }
                putJsonObject("quantity") { put("type", "string"); put("description", "Тираж, например «500 шт.»") }
                putJsonObject("details") { put("type", "string"); put("description", "Формат, материал, стороны печати") }
                putJsonObject("pricing_items") {
                    put("type", "array")
                    put("description", "Позиции прайса для расчёта этой строки корзины")
                    put("items", pricingItemSchema())
                }
            }
            putJsonArray("required") { add("action") }
        }
    ))
    add(ToolSpec(
        name = "attach_file_to_order",
        description = "Прикрепить файл клиента или сгенерированный визуальный прототип к текущему заказу и переслать его в чат менеджеров. " +
            "Вызывайте, когда клиент одобряет показанный прототип для заказа или просит приложить/передать файл или картинку менеджеру (не вызывайте для случайных/шуточных картинок, не относящихся к заказу).",
        parameters = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                putJsonObject("message_id") {
                    put("type", "integer")
                    put("description", "ID вложения из блока «Вложения» (если не указан — берётся самый свежий прототип или файл)")
                }
                putJsonObject("kind") {
                    put("type", "string")
                    put("description", "prototype (визуальный прототип) или any (любой последний файл)")
                }
                putJsonObject("comment") {
                    put("type", "string")
                    put("description", "Короткая пометка для менеджера, например «Согласованный чёрный макет»")
                }
            }
        }
    ))
    if (canGenerateImages) {
        add(ToolSpec(
            name = "generate_prototype",
            description = "Запустить генерацию визуального прототипа (картинки-макета) для клиента. Вызывайте после расчёта/корзины (если они тоже просились), когда клиент просит показать пример дизайна.",
            parameters = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                putJsonObject("properties") {
                    putJsonObject("prompt") {
                        put("type", "string")
                        put("description", "Подробное описание визуального прототипа (изделие, стиль, цвета, композиция, без персональных данных)")
                    }
                }
                putJsonArray("required") { add("prompt") }
            }
        ))
    }
}

internal fun parseToolPricingLines(element: JsonElement?): List<PricingLine> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val code = obj["code"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        PricingLine(
            type = type,
            code = code,
            quantity = obj["quantity"]?.jsonPrimitive?.contentOrNull?.trim(),
            sides = obj["sides"]?.jsonPrimitive?.intOrNull,
            layers = obj["layers"]?.jsonPrimitive?.intOrNull,
            width_mm = obj["width_mm"]?.jsonPrimitive?.doubleOrNull,
            height_mm = obj["height_mm"]?.jsonPrimitive?.doubleOrNull,
            diameter_mm = obj["diameter_mm"]?.jsonPrimitive?.doubleOrNull
        )
    }
}
