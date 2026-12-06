package com.azarin.typography.calculation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import com.azarin.typography.calculation.models.MaterialPriceList
import com.azarin.typography.calculation.models.OperationPriceList
import com.azarin.typography.calculation.models.ProductPriceList
import com.azarin.typography.desktop.PriceCatalog

class PriceListProvider(documents: JsonObject) {
    private val json = Json { ignoreUnknownKeys = true }
    val products = json.decodeFromJsonElement<ProductPriceList>(documents.getValue("products"))
    val materials = json.decodeFromJsonElement<MaterialPriceList>(documents.getValue("materials"))
    val allMaterials = materials.wood + materials.plastic + materials.composite + materials.film +
        materials.magnetic + materials.foam + materials.adhesive
    val operations = json.decodeFromJsonElement<OperationPriceList>(documents.getValue("operations"))
    private val provisional = PriceCatalog.provisionalKeys(documents)

    internal fun provisionalMaterial(material: String) = provisional.any { it.startsWith("materials/") && it.substringAfterLast('/') == material }
    internal fun provisionalMilling(material: String, tier: Int) =
        "operations/cutting/frezernaya/prices_by_material/$material/$tier/price" in provisional
}
