package com.azarin.typography.analysis

import org.tartarus.snowball.ext.russianStemmer
import java.util.Locale

internal object RussianStemmer {
    fun stem(word: String): String {
        val normalized = word.lowercase(Locale.ROOT).replace('ё', 'е')
        if (normalized.any { it !in 'а'..'я' }) return normalized
        return russianStemmer().apply {
            current = normalized
            stem()
        }.current
    }
}
