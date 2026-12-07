package com.azarin.typography.bot

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Pickup points used by the checkout buttons and by the post-order review links. */
internal enum class PickupBranch(val id: String, val label: String, val address: String, val mapQuery: String) {
    KRYLOVA("krylova", "Крылова, 38", "Крылова, 38 · метро «Маршала Покрышкина»", "Азарин Крылова 38"),
    KRASNY("krasny", "Красный проспект, 31", "Красный проспект, 31 · метро «Площадь Ленина»", "Азарин Красный проспект 31"),
    KOROLEVA("koroleva", "Королёва, 40 к. 9", "Королёва, 40 к. 9 · фабрика резки", "Азарин Королёва 40"),
    DELIVERY("delivery", "Доставка", "Доставка по Новосибирску", "");

    fun maps(): List<Pair<String, String>> {
        if (mapQuery.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(mapQuery, StandardCharsets.UTF_8).replace("+", "%20")
        return listOf(
            "2ГИС" to "https://2gis.ru/novosibirsk/search/$encoded",
            "Яндекс Карты" to "https://yandex.ru/maps/?text=$encoded"
        )
    }

    companion object {
        fun byId(id: String?): PickupBranch? = entries.firstOrNull { it.id == id }

        fun byAddress(text: String?): PickupBranch? {
            val value = text.orEmpty().lowercase()
            return when {
                "крылова" in value -> KRYLOVA
                "красный" in value || "ленина" in value -> KRASNY
                "корол" in value -> KOROLEVA
                "доставк" in value -> DELIVERY
                else -> null
            }
        }
    }
}
