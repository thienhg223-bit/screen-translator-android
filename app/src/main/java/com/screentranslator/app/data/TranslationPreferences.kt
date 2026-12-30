package com.screentranslator.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.mlkit.nl.translate.TranslateLanguage
import com.screentranslator.app.model.LanguageCatalog
import com.screentranslator.app.model.LanguageOption
import com.screentranslator.app.model.LanguagePair
import com.screentranslator.app.model.TranslationMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "screen_translator_settings"
)

data class UserTranslationConfig(
    val sourceLanguage: LanguageOption = LanguageCatalog.defaultSource,
    val targetLanguage: LanguageOption = LanguageCatalog.defaultTarget,
    val translationMode: TranslationMode = TranslationMode.SUBTITLE,
    val recentPairs: List<LanguagePair> = LanguageCatalog.defaultRecentPairs
)

/**
 * Lưu trữ cấu hình ngôn ngữ nguồn, ngôn ngữ đích, chế độ dịch và 5 cặp ngôn ngữ dùng gần nhất.
 */
class TranslationPreferences(private val context: Context) {

    val configFlow: Flow<UserTranslationConfig> = context.dataStore.data.map { prefs ->
        val sourceCode = prefs[KEY_SOURCE_LANG] ?: TranslateLanguage.ENGLISH
        val targetCode = prefs[KEY_TARGET_LANG] ?: TranslateLanguage.VIETNAMESE
        val modeName = prefs[KEY_TRANSLATION_MODE] ?: TranslationMode.SUBTITLE.name
        val rawRecent = prefs[KEY_RECENT_PAIRS]

        val mode = runCatching { TranslationMode.valueOf(modeName) }
            .getOrDefault(TranslationMode.SUBTITLE)

        val srcOption = LanguageCatalog.fromCode(sourceCode, TranslateLanguage.ENGLISH)
        val dstOption = LanguageCatalog.fromCode(targetCode, TranslateLanguage.VIETNAMESE)

        val parsedRecent = parseRecentPairs(rawRecent, LanguagePair(srcOption.code, dstOption.code))

        UserTranslationConfig(
            sourceLanguage = srcOption,
            targetLanguage = dstOption,
            translationMode = mode,
            recentPairs = parsedRecent
        )
    }

    suspend fun setLanguagePair(sourceCode: String, targetCode: String) {
        if (sourceCode == targetCode) return
        context.dataStore.edit { prefs ->
            prefs[KEY_SOURCE_LANG] = sourceCode
            prefs[KEY_TARGET_LANG] = targetCode
            val updatedRecent = pushRecentPair(
                rawExisting = prefs[KEY_RECENT_PAIRS],
                newPair = LanguagePair(sourceCode, targetCode)
            )
            prefs[KEY_RECENT_PAIRS] = serializeRecentPairs(updatedRecent)
        }
    }

    suspend fun setSourceLanguage(language: LanguageOption) {
        context.dataStore.edit { prefs ->
            val currentSrc = prefs[KEY_SOURCE_LANG] ?: TranslateLanguage.ENGLISH
            val currentDst = prefs[KEY_TARGET_LANG] ?: TranslateLanguage.VIETNAMESE
            val newSrc = language.code
            val newDst = if (newSrc == currentDst) currentSrc else currentDst
            prefs[KEY_SOURCE_LANG] = newSrc
            prefs[KEY_TARGET_LANG] = newDst
            val updatedRecent = pushRecentPair(
                rawExisting = prefs[KEY_RECENT_PAIRS],
                newPair = LanguagePair(newSrc, newDst)
            )
            prefs[KEY_RECENT_PAIRS] = serializeRecentPairs(updatedRecent)
        }
    }

    suspend fun setTargetLanguage(language: LanguageOption) {
        context.dataStore.edit { prefs ->
            val currentSrc = prefs[KEY_SOURCE_LANG] ?: TranslateLanguage.ENGLISH
            val currentDst = prefs[KEY_TARGET_LANG] ?: TranslateLanguage.VIETNAMESE
            val newDst = language.code
            val newSrc = if (newDst == currentSrc) currentDst else currentSrc
            prefs[KEY_SOURCE_LANG] = newSrc
            prefs[KEY_TARGET_LANG] = newDst
            val updatedRecent = pushRecentPair(
                rawExisting = prefs[KEY_RECENT_PAIRS],
                newPair = LanguagePair(newSrc, newDst)
            )
            prefs[KEY_RECENT_PAIRS] = serializeRecentPairs(updatedRecent)
        }
    }

    suspend fun swapLanguages(currentSourceCode: String, currentTargetCode: String) {
        if (currentSourceCode == currentTargetCode) return
        setLanguagePair(sourceCode = currentTargetCode, targetCode = currentSourceCode)
    }

    suspend fun setTranslationMode(mode: TranslationMode) {
        context.dataStore.edit { prefs ->
            prefs[KEY_TRANSLATION_MODE] = mode.name
        }
    }

    private fun parseRecentPairs(raw: String?, activePair: LanguagePair): List<LanguagePair> {
        val fromPrefs = raw
            ?.split("|")
            ?.mapNotNull { LanguagePair.deserialize(it) }
            .orEmpty()

        val merged = buildList {
            if (activePair.sourceCode != activePair.targetCode) {
                add(activePair)
            }
            addAll(fromPrefs)
            addAll(LanguageCatalog.defaultRecentPairs)
        }.distinct()

        return merged.take(MAX_RECENT_PAIRS)
    }

    private fun pushRecentPair(rawExisting: String?, newPair: LanguagePair): List<LanguagePair> {
        return parseRecentPairs(rawExisting, newPair)
    }

    private fun serializeRecentPairs(pairs: List<LanguagePair>): String {
        return pairs.take(MAX_RECENT_PAIRS).joinToString("|") { it.serialize() }
    }

    companion object {
        private const val MAX_RECENT_PAIRS = 5
        private val KEY_SOURCE_LANG = stringPreferencesKey("source_language")
        private val KEY_TARGET_LANG = stringPreferencesKey("target_language")
        private val KEY_TRANSLATION_MODE = stringPreferencesKey("translation_mode")
        private val KEY_RECENT_PAIRS = stringPreferencesKey("recent_language_pairs")
    }
}
