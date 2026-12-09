package com.azarin.typography.bot

import com.azarin.typography.desktop.PickupBranchConfig
import com.azarin.typography.desktop.defaultPickupBranches
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** Pickup points used by the checkout buttons and by the post-order review links. */
internal enum class PickupBranch(val id: String, val label: String, val address: String, val mapQuery: String) {
    KRYLOVA("krylova", "Крылова, 38", "Крылова, 38 · метро «Маршала Покрышкина»", "Азарин Крылова 38"),
    KRASNY("krasny", "Красный проспект, 31", "Красный проспект, 31 · метро «Площадь Ленина»", "Азарин Красный проспект 31"),
    KOROLEVA("koroleva", "Королёва, 40 к. 9", "Королёва, 40 к. 9 · фабрика резки", "Азарин Королёва 40"),
    DELIVERY("delivery", "Доставка", "Доставка по Новосибирску", "");

    fun maps(): List<Pair<String, String>> = branchMapLinks(mapQuery)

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

internal fun branchMapLinks(mapQuery: String, citySlug: String = "novosibirsk"): List<Pair<String, String>> {
    if (mapQuery.isBlank()) return emptyList()
    val encoded = URLEncoder.encode(mapQuery, StandardCharsets.UTF_8).replace("+", "%20")
    val twoGisUrl = if (citySlug.isBlank()) "https://2gis.ru/search/$encoded"
        else "https://2gis.ru/${citySlug.trim()}/search/$encoded"
    return listOf(
        "2ГИС" to twoGisUrl,
        "Яндекс Карты" to "https://yandex.ru/maps/?text=$encoded"
    )
}

internal fun PickupBranchConfig.maps(citySlug: String = "novosibirsk"): List<Pair<String, String>> =
    branchMapLinks(mapQuery, citySlug)

internal fun findPickupBranch(branches: List<PickupBranchConfig>, id: String?): PickupBranchConfig? {
    if (id.isNullOrBlank()) return null
    val active = branches.ifEmpty { defaultPickupBranches() }
    return active.firstOrNull { it.id == id }
        ?: defaultPickupBranches().firstOrNull { it.id == id }
}

internal fun findPickupBranchByAddress(branches: List<PickupBranchConfig>, address: String?): PickupBranchConfig? {
    val value = address.orEmpty().lowercase()
    if (value.isBlank()) return null
    val active = branches.ifEmpty { defaultPickupBranches() }
    active.firstOrNull { value.contains(it.label.lowercase()) || value.contains(it.address.lowercase()) }?.let { return it }
    return PickupBranch.byAddress(address)?.let { legacy ->
        active.firstOrNull { it.id == legacy.id }
            ?: PickupBranchConfig(legacy.id, legacy.label, legacy.address, legacy.mapQuery)
    }
}
