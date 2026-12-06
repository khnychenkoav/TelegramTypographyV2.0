package com.azarin.typography.calculation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import com.azarin.typography.calculation.models.MaterialPriceList
import com.azarin.typography.calculation.models.OperationPriceList
import com.azarin.typography.calculation.models.ProductPriceList

class PriceListProvider(documents: JsonObject) {
    private val json = Json { ignoreUnknownKeys = true }
    val products = json.decodeFromJsonElement<ProductPriceList>(documents.getValue("products"))
    val materials = json.decodeFromJsonElement<MaterialPriceList>(documents.getValue("materials"))
    val allMaterials = materials.wood + materials.plastic + materials.composite + materials.film +
        materials.magnetic + materials.foam + materials.adhesive
    val operations = json.decodeFromJsonElement<OperationPriceList>(documents.getValue("operations"))
}
