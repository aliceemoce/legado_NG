package io.legado.app.model

import io.legado.app.help.ContentReadability
import kotlin.math.roundToInt

data class ChapterScoreInput(
    val id: String,
    val content: String,
    val matchType: String = "index_aligned"
)

data class ChapterScoreOutput(
    val id: String,
    val nonSpaceChars: Int,
    val readable: Boolean,
    val flags: List<String>,
    val qualityScore: Int,
    val verdict: String,
    val clusterId: Int,
    val clusterSize: Int,
    val consensusSimilarity: Double
)

/**
 * Pure scoring helpers shared by multi-source chapter completion and tests.
 * The consensus/quality heuristics are ported from the desktop multi-source comparison service.
 */
object ChapterQualityScorer {
    private val htmlTagRegex = Regex("(?is)<[^>]{0,2000}>")
    private val compactRegex = Regex("[\\s\\p{P}\\p{S}]+")

    private val imgRegex = Regex("<img[^>]*>", RegexOption.IGNORE_CASE)
    private val hanRegex = Regex("\\p{sc=Han}")
    private val boldBigTagRegex = Regex("<(?:b|strong|big|h[1-6])\\b[^>]*>", RegexOption.IGNORE_CASE)

    /** 句内 img 占全部 img 的最低比例 */
    private const val MIN_INLINE_IMAGE_RATIO = 0.6
    /** 句内 img 占汉字数的最低密度 */
    private const val MIN_INLINE_IMAGE_DENSITY = 0.02

    private data class ImageSlotStats(
        val hanCount: Int,
        val totalImgs: Int,
        val inlineImgs: Int,
        val standaloneImgs: Int
    )

    private fun analyzeImageSlots(content: String): ImageSlotStats {
        var totalImgs = 0
        var inlineImgs = 0
        var standaloneImgs = 0
        content.split('\n').forEach { line ->
            val imgs = imgRegex.findAll(line).count()
            if (imgs == 0) return@forEach
            totalImgs += imgs
            val rest = imgRegex.replace(line, "")
            if (hanRegex.containsMatchIn(rest)) {
                inlineImgs += imgs
            } else {
                standaloneImgs += imgs
            }
        }
        val hanCount = hanRegex.findAll(content).count()
        return ImageSlotStats(hanCount, totalImgs, inlineImgs, standaloneImgs)
    }

    private val antiCrawlMarkers = listOf(
        "正在手打中",
        "请稍候",
        "本章未完",
        "防盗章",
        "请刷新",
        "转码失败",
        "章节内容缺失",
        "最新网址",
        "请安装",
    )

    private val htmlOrErrorMarkers = listOf(
        "<!doctype",
        "<html",
        "404 not found",
        "502 bad gateway",
        "cloudflare",
        "just a moment...",
        "attention required",
    )

    fun plainText(content: String): String {
        return htmlTagRegex.replace(content) { " " }
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    fun nonSpaceCount(content: String): Int {
        return plainText(content).count { !it.isWhitespace() }
    }

    private fun compact(content: String): String {
        return compactRegex.replace(content, "").lowercase()
    }

    fun detectFlags(
        content: String,
        nonSpace: Int,
        rules: SourceSwitchRules = SourceSwitchRules.DEFAULT,
    ): List<String> {
        val flags = ArrayList<String>()
        if (nonSpace == 0) {
            flags.add("empty")
        } else if (rules.chapterTooShort.enabled && nonSpace < rules.chapterTooShort.threshold) {
            flags.add("very_short")
        }
        if (rules.garbled.enabled &&
            content.count { it == '\uFFFD' } > rules.garbled.threshold
        ) {
            flags.add("garbled_replacement_chars")
        }
        if (rules.antiCrawlText.enabled && antiCrawlMarkers.any { content.contains(it) }) {
            flags.add("possible_anti_crawl_or_incomplete")
        }
        val lower = content.lowercase()
        if (rules.errorPage.enabled && htmlOrErrorMarkers.any { lower.contains(it) }) {
            flags.add("html_or_site_error_page")
        }
        val slots = analyzeImageSlots(content)
        if (rules.imageSlots.enabled &&
            slots.hanCount > 0 &&
            slots.inlineImgs >= rules.imageSlots.threshold &&
            slots.totalImgs > 0 &&
            slots.inlineImgs.toDouble() / slots.totalImgs >= MIN_INLINE_IMAGE_RATIO &&
            slots.inlineImgs.toDouble() / slots.hanCount >= MIN_INLINE_IMAGE_DENSITY
        ) {
            flags.add("anti_crawl_image_slots")
        }
        if (rules.inlineMarkup.enabled &&
            boldBigTagRegex.findAll(content).count() >= rules.inlineMarkup.threshold
        ) {
            flags.add("source_inline_markup")
        }
        if (!ContentReadability.isReadable(content)) {
            flags.add("not_readable")
        }
        return flags
    }

    fun evaluateCurrent(
        content: String?,
        rules: SourceSwitchRules = SourceSwitchRules.DEFAULT,
    ): ChapterScoreOutput? {
        if (content == null) return null
        val nonSpace = nonSpaceCount(content)
        val flags = detectFlags(content, nonSpace, rules)
        val readable = "not_readable" !in flags && "empty" !in flags
        return ChapterScoreOutput(
            id = "current",
            nonSpaceChars = nonSpace,
            readable = readable,
            flags = flags,
            qualityScore = baseScore(nonSpace, flags, "current"),
            verdict = verdictOf(baseScore(nonSpace, flags, "current")),
            clusterId = 0,
            clusterSize = 1,
            consensusSimilarity = 0.0
        )
    }

    fun score(
        inputs: List<ChapterScoreInput>,
        rules: SourceSwitchRules = SourceSwitchRules.DEFAULT,
    ): List<ChapterScoreOutput> {
        if (inputs.isEmpty()) return emptyList()
        val nonSpaceByIndex = inputs.map { nonSpaceCount(it.content) }
        val flagsByIndex = inputs.mapIndexed { index, input ->
            detectFlags(input.content, nonSpaceByIndex[index], rules)
        }
        val readableByIndex = inputs.indices.map { index ->
            "not_readable" !in flagsByIndex[index] && "empty" !in flagsByIndex[index]
        }
        val compactByIndex = inputs.mapIndexed { index, input ->
            if (readableByIndex[index]) compact(plainText(input.content)) else ""
        }
        val shinglesByIndex = compactByIndex.map { text ->
            buildShingles(text.take(4000), k = 5)
        }

        val pairSim = HashMap<Long, Double>()
        val pairContain = HashMap<Long, Double>()
        for (i in inputs.indices) {
            for (j in i + 1 until inputs.size) {
                val si = shinglesByIndex[i]
                val sj = shinglesByIndex[j]
                val key = pairKey(i, j)
                pairSim[key] = jaccardSimilarity(si, sj)
                pairContain[key] = containmentSimilarity(si, sj)
            }
        }

        val visited = BooleanArray(inputs.size)
        val rawClusters = ArrayList<List<Int>>()
        for (start in inputs.indices) {
            if (visited[start]) continue
            visited[start] = true
            val cluster = ArrayList<Int>()
            val queue = ArrayDeque<Int>()
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                cluster.add(current)
                val sc = shinglesByIndex[current]
                for (other in inputs.indices) {
                    if (visited[other]) continue
                    val so = shinglesByIndex[other]
                    val sim = pairSim[pairKey(current, other)] ?: 0.0
                    val contain = pairContain[pairKey(current, other)] ?: 0.0
                    if (sim >= 0.35 || (minOf(sc.size, so.size) >= 30 && contain >= 0.50)) {
                        visited[other] = true
                        queue.addLast(other)
                    }
                }
            }
            rawClusters.add(cluster)
        }

        fun healthyCount(cluster: List<Int>): Int {
            return cluster.count { index ->
                val flags = flagsByIndex[index]
                "html_or_site_error_page" !in flags &&
                    "possible_anti_crawl_or_incomplete" !in flags &&
                    "garbled_replacement_chars" !in flags &&
                    "anti_crawl_image_slots" !in flags &&
                    "source_inline_markup" !in flags &&
                    readableByIndex[index]
            }
        }

        val sortedClusters = rawClusters.sortedWith(
            compareByDescending<List<Int>> { healthyCount(it) }
                .thenByDescending { it.size }
                .thenByDescending { cluster ->
                    medianInt(cluster.map { nonSpaceByIndex[it] })
                }
        )
        val clusterIdByIndex = HashMap<Int, Int>()
        val clusterSizeByIndex = HashMap<Int, Int>()
        val peersByCluster = HashMap<Int, List<Int>>()
        val primaryMedianLen = sortedClusters.firstOrNull()?.let { cluster ->
            medianInt(cluster.map { nonSpaceByIndex[it] })
        } ?: 0
        val primaryClusterId = if (sortedClusters.isNotEmpty()) 1 else 0
        sortedClusters.forEachIndexed { idx, cluster ->
            val clusterId = idx + 1
            peersByCluster[clusterId] = cluster
            cluster.forEach { index ->
                clusterIdByIndex[index] = clusterId
                clusterSizeByIndex[index] = cluster.size
            }
        }

        return inputs.mapIndexed { index, input ->
            val clusterId = clusterIdByIndex[index] ?: 0
            val clusterSize = clusterSizeByIndex[index] ?: 1
            val peers = peersByCluster[clusterId].orEmpty().filter { it != index }
            val avgSim = if (peers.isEmpty()) 1.0 else {
                peers.map { peer -> pairSim[pairKey(index, peer)] ?: 0.0 }.average()
            }
            val nonSpace = nonSpaceByIndex[index]
            val flags = flagsByIndex[index]
            val readable = readableByIndex[index]
            var score = 50
            score += when {
                nonSpace >= 1200 -> 20
                nonSpace >= 400 -> 10
                nonSpace >= 120 -> -15
                else -> -35
            }
            if (sortedClusters.isNotEmpty() && sortedClusters[0].size >= 2) {
                score += if (clusterId == primaryClusterId) 20 else -30
                if (clusterId == primaryClusterId && primaryMedianLen >= 400 &&
                    nonSpace < (primaryMedianLen * 0.45).toInt()
                ) {
                    score -= 20
                }
            }
            score += when (input.matchType) {
                "title_exact" -> 10
                "title_similar", "chapter_number", "index_aligned" -> 5
                else -> 0
            }
            if ("garbled_replacement_chars" in flags) score -= 25
            if ("possible_anti_crawl_or_incomplete" in flags) score -= 30
            if ("html_or_site_error_page" in flags) score -= 45
            if ("anti_crawl_image_slots" in flags) score -= 30
            if ("source_inline_markup" in flags) score -= 25
            if (!readable) score -= 40
            val clamped = score.coerceIn(0, 100)
            ChapterScoreOutput(
                id = input.id,
                nonSpaceChars = nonSpace,
                readable = readable,
                flags = flags,
                qualityScore = clamped,
                verdict = verdictOf(clamped),
                clusterId = clusterId,
                clusterSize = clusterSize,
                consensusSimilarity = (avgSim * 1000.0).roundToInt() / 1000.0
            )
        }
    }

    private fun baseScore(nonSpace: Int, flags: List<String>, matchType: String): Int {
        var score = 50
        score += when {
            nonSpace >= 1200 -> 20
            nonSpace >= 400 -> 10
            nonSpace >= 120 -> -15
            else -> -35
        }
        if ("garbled_replacement_chars" in flags) score -= 25
        if ("possible_anti_crawl_or_incomplete" in flags) score -= 30
        if ("html_or_site_error_page" in flags) score -= 45
        if ("anti_crawl_image_slots" in flags) score -= 30
        if ("source_inline_markup" in flags) score -= 25
        if ("not_readable" in flags) score -= 40
        if (matchType == "title_exact") score += 10
        return score.coerceIn(0, 100)
    }

    private fun verdictOf(score: Int): String = when {
        score >= 70 -> "PASS"
        score >= 40 -> "SUSPECT"
        else -> "REJECT"
    }

    private fun buildShingles(text: String, k: Int): Set<String> {
        if (text.isEmpty()) return emptySet()
        if (text.length <= k) return setOf(text)
        val result = HashSet<String>(text.length - k + 1)
        for (index in 0..text.length - k) {
            result.add(text.substring(index, index + k))
        }
        return result
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val intersection = a.count { it in b }
        val union = a.size + b.size - intersection
        return if (union == 0) 0.0 else intersection.toDouble() / union
    }

    private fun containmentSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val smaller = minOf(a.size, b.size)
        if (smaller == 0) return 0.0
        val intersection = a.count { it in b }
        return intersection.toDouble() / smaller
    }

    private fun pairKey(a: Int, b: Int): Long {
        return if (a < b) (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)
        else (b.toLong() shl 32) or (a.toLong() and 0xffffffffL)
    }

    private fun medianInt(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle]
        else (sorted[middle - 1] + sorted[middle]) / 2
    }
}
