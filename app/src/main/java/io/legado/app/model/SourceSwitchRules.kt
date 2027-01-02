package io.legado.app.model

import com.google.gson.JsonObject
import io.legado.app.utils.GSON

/**
 * 单条自动换源规则：是否启用 + 触发阈值（无阈值语义的规则阈值为 0）。
 */
data class SourceSwitchRule(
    val enabled: Boolean = true,
    val threshold: Int = 0,
)

/**
 * 自动换源规则集，纯数据对象，不依赖 Android，可在单元测试里直接构造。
 *
 * 规则 id 与 [ChapterQualityScorer] 产出的 flag 一一对应：
 * 关掉的规则不再产出对应 flag，因此既不会触发自动换源，也不会进入多源补全的可疑清单。
 */
data class SourceSwitchRules(
    val chapterTooShort: SourceSwitchRule = SourceSwitchRule(true, 120),
    val garbled: SourceSwitchRule = SourceSwitchRule(true, 3),
    val antiCrawlText: SourceSwitchRule = SourceSwitchRule(true, 0),
    val errorPage: SourceSwitchRule = SourceSwitchRule(true, 0),
    val imageSlots: SourceSwitchRule = SourceSwitchRule(true, 8),
    val inlineMarkup: SourceSwitchRule = SourceSwitchRule(true, 3),
) {

    fun rule(id: String): SourceSwitchRule? = when (id) {
        ID_CHAPTER_TOO_SHORT -> chapterTooShort
        ID_GARBLED -> garbled
        ID_ANTI_CRAWL_TEXT -> antiCrawlText
        ID_ERROR_PAGE -> errorPage
        ID_IMAGE_SLOTS -> imageSlots
        ID_INLINE_MARKUP -> inlineMarkup
        else -> null
    }

    fun withRule(id: String, rule: SourceSwitchRule): SourceSwitchRules = when (id) {
        ID_CHAPTER_TOO_SHORT -> copy(chapterTooShort = rule)
        ID_GARBLED -> copy(garbled = rule)
        ID_ANTI_CRAWL_TEXT -> copy(antiCrawlText = rule)
        ID_ERROR_PAGE -> copy(errorPage = rule)
        ID_IMAGE_SLOTS -> copy(imageSlots = rule)
        ID_INLINE_MARKUP -> copy(inlineMarkup = rule)
        else -> this
    }

    fun withEnabled(id: String, enabled: Boolean): SourceSwitchRules =
        rule(id)?.let { withRule(id, it.copy(enabled = enabled)) } ?: this

    fun withThreshold(id: String, threshold: Int): SourceSwitchRules {
        val current = rule(id) ?: return this
        return withRule(id, current.copy(threshold = threshold.coerceAtLeast(0)))
    }

    /** 已启用规则对应的 flag 集合，命中即触发自动换源。 */
    fun triggerFlags(): Set<String> = buildSet {
        if (chapterTooShort.enabled) add(FLAG_VERY_SHORT)
        if (garbled.enabled) add(FLAG_GARBLED)
        if (antiCrawlText.enabled) add(FLAG_ANTI_CRAWL_TEXT)
        if (errorPage.enabled) add(FLAG_ERROR_PAGE)
        if (imageSlots.enabled) add(FLAG_IMAGE_SLOTS)
        if (inlineMarkup.enabled) add(FLAG_INLINE_MARKUP)
    }

    fun toJson(): String {
        val json = JsonObject()
        ids().forEach { id ->
            val rule = rule(id) ?: return@forEach
            json.add(id, JsonObject().apply {
                addProperty("enabled", rule.enabled)
                addProperty("threshold", rule.threshold)
            })
        }
        return GSON.toJson(json)
    }

    companion object {
        const val ID_CHAPTER_TOO_SHORT = "chapter_too_short"
        const val ID_GARBLED = "garbled"
        const val ID_ANTI_CRAWL_TEXT = "anti_crawl_text"
        const val ID_ERROR_PAGE = "error_page"
        const val ID_IMAGE_SLOTS = "image_slots"
        const val ID_INLINE_MARKUP = "inline_markup"

        const val FLAG_VERY_SHORT = "very_short"
        const val FLAG_GARBLED = "garbled_replacement_chars"
        const val FLAG_ANTI_CRAWL_TEXT = "possible_anti_crawl_or_incomplete"
        const val FLAG_ERROR_PAGE = "html_or_site_error_page"
        const val FLAG_IMAGE_SLOTS = "anti_crawl_image_slots"
        const val FLAG_INLINE_MARKUP = "source_inline_markup"

        val DEFAULT = SourceSwitchRules()

        fun ids(): List<String> = listOf(
            ID_CHAPTER_TOO_SHORT,
            ID_GARBLED,
            ID_ANTI_CRAWL_TEXT,
            ID_ERROR_PAGE,
            ID_IMAGE_SLOTS,
            ID_INLINE_MARKUP,
        )

        /**
         * 解析偏好里保存的规则 JSON；缺字段、坏 JSON 一律回落默认值，不抛异常。
         */
        fun fromJson(json: String?): SourceSwitchRules {
            if (json.isNullOrBlank()) return DEFAULT
            val root = runCatching { GSON.fromJson(json, JsonObject::class.java) }.getOrNull()
                ?: return DEFAULT
            var rules = DEFAULT
            ids().forEach { id ->
                val element = root.get(id)
                if (element == null || !element.isJsonObject) return@forEach
                val obj = element.asJsonObject
                val current = rules.rule(id) ?: return@forEach
                val enabled = if (obj.has("enabled") && !obj.get("enabled").isJsonNull) {
                    runCatching { obj.get("enabled").asBoolean }.getOrDefault(current.enabled)
                } else {
                    current.enabled
                }
                val threshold = if (obj.has("threshold") && !obj.get("threshold").isJsonNull) {
                    runCatching { obj.get("threshold").asInt }.getOrDefault(current.threshold)
                } else {
                    current.threshold
                }
                rules = rules.withRule(id, SourceSwitchRule(enabled, threshold.coerceAtLeast(0)))
            }
            return rules
        }
    }
}
