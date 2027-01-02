package io.legado.app.model

import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.ContentReadability
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ChapterContentEditService
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.StringUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.max

data class MultiSourceChapterOptions(
    val onlyIncomplete: Boolean = true,
    val write: Boolean = false,
    val minCompleteChars: Int = 400,
    val maxSources: Int = 20,
    val concurrency: Int = 4,
    val perSourceTimeoutMs: Long = 20_000L,
    val forceReplace: Boolean = false
)

data class MultiSourceCurrentSnapshot(
    val exists: Boolean,
    val chars: Int,
    val nonSpaceChars: Int,
    val sha256: String?,
    val readable: Boolean,
    val flags: List<String>,
    val qualityScore: Int = 0,
    val verdict: String = "REJECT"
)

data class MultiSourceCandidateReport(
    val sourceOrder: Int,
    val sourceUrl: String,
    val sourceName: String,
    val matchedBookUrl: String,
    val matchedChapterUrl: String,
    val matchedChapterIndex: Int,
    val matchedChapterTitle: String,
    val matchType: String,
    val contentChars: Int,
    val nonSpaceChars: Int,
    val contentSha256: String,
    val flags: List<String>,
    val qualityScore: Int,
    val verdict: String,
    val clusterId: Int,
    val clusterSize: Int,
    val consensusSimilarity: Double,
    val contentPreview: String
)

data class MultiSourceChapterResult(
    val chapterIndex: Int,
    val chapterTitle: String,
    val chapterUrl: String,
    val action: String,
    val message: String,
    val current: MultiSourceCurrentSnapshot,
    val selected: MultiSourceCandidateReport?,
    val candidates: List<MultiSourceCandidateReport>,
    val candidateCount: Int,
    val saved: Boolean,
    val revisionId: String?
)

data class MultiSourceSourceReport(
    val sourceOrder: Int,
    val sourceName: String,
    val sourceUrl: String,
    val status: String,
    val message: String,
    val fetchedChapters: Int,
    val failedChapters: Int
)

data class MultiSourceCompletionReport(
    val results: List<MultiSourceChapterResult>,
    val sourceReports: List<MultiSourceSourceReport>,
    val sourceCount: Int,
    val elapsedMs: Long,
    val warnings: List<String> = emptyList()
)

private data class RawChapterCandidate(
    val targetChapterIndex: Int,
    val sourceOrder: Int,
    val source: BookSource,
    val matchedBook: Book,
    val matchedChapter: BookChapter,
    val matchType: String,
    val content: String
)

private data class SourceFetchOutcome(
    val sourceOrder: Int,
    val source: BookSource,
    val status: String,
    val message: String,
    val candidates: List<RawChapterCandidate> = emptyList(),
    val failedChapters: Int = 0
)

private data class ScoredChapterCandidate(
    val raw: RawChapterCandidate,
    val score: ChapterScoreOutput,
    val contentSha256: String,
    val contentChars: Int
)

object MultiSourceChapterCompleter {
    const val MAX_TARGET_CHAPTERS = 20
    const val MAX_SOURCES_LIMIT = 100
    private const val SUSPICIOUS_FLAGS_MESSAGE = "候选正文疑似不完整"
    private val chapterNumberRegex = Regex(
        "第\\s*([\\d零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)\\s*[章节篇回集话]"
    )
    private val titleNoiseRegex = Regex("[\\s\\p{P}\\p{S}]+")

    suspend fun complete(
        book: Book,
        chapters: List<BookChapter>,
        options: MultiSourceChapterOptions
    ): MultiSourceCompletionReport = coroutineScope {
        val startedAt = System.currentTimeMillis()
        val warnings = ArrayList<String>()
        val orderedTargets = chapters.distinctBy { it.index }.sortedBy { it.index }
        if (orderedTargets.size > MAX_TARGET_CHAPTERS) {
            warnings.add("单次最多补全 $MAX_TARGET_CHAPTERS 章，已截取前 $MAX_TARGET_CHAPTERS 章")
        }
        val targets = orderedTargets.take(MAX_TARGET_CHAPTERS)
        require(targets.isNotEmpty()) { "未选择任何章节" }

        val currentByIndex = targets.associate { chapter ->
            val raw = BookHelp.getContent(book, chapter)
            chapter.index to CurrentContent(
                raw = raw,
                sha = raw?.let(ChapterContentEditService::sha256),
                evaluation = ChapterQualityScorer.evaluateCurrent(raw)
            )
        }
        val completedTargets = targets.filter { target ->
            val current = currentByIndex.getValue(target.index)
            current.evaluation?.let { eval ->
                isCompleteCurrent(eval, options.minCompleteChars)
            } == true
        }
        val targetsToFetch = if (options.onlyIncomplete) {
            targets.filterNot { it.index in completedTargets.map(BookChapter::index).toSet() }
        } else {
            targets
        }

        val candidatesByChapter = HashMap<Int, MutableList<RawChapterCandidate>>()
        val sourceReports = ArrayList<MultiSourceSourceReport>()
        var sourceCount = 0

        if (targetsToFetch.isNotEmpty()) {
            val sources = selectSources(book, options.maxSources.coerceIn(1, MAX_SOURCES_LIMIT))
            sourceCount = sources.size
            val concurrency = options.concurrency.coerceIn(1, 16)
            val semaphore = Semaphore(concurrency)
            val perSourceTimeout = options.perSourceTimeoutMs.coerceAtLeast(1_000L)
            val outcomes = sources.mapIndexed { order, source ->
                async {
                    semaphore.withPermit {
                        try {
                            withTimeoutOrNull(perSourceTimeout) {
                                fetchSource(source, order, book, targetsToFetch)
                            } ?: SourceFetchOutcome(
                                sourceOrder = order,
                                source = source,
                                status = "timeout",
                                message = "单源超时 ${perSourceTimeout}ms"
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            currentCoroutineContext().ensureActive()
                            SourceFetchOutcome(
                                sourceOrder = order,
                                source = source,
                                status = "error",
                                message = e.localizedMessage ?: e.javaClass.simpleName
                            )
                        }
                    }
                }
            }.awaitAll()
            outcomes.sortedBy { it.sourceOrder }.forEach { outcome ->
                sourceReports.add(
                    MultiSourceSourceReport(
                        sourceOrder = outcome.sourceOrder,
                        sourceName = outcome.source.bookSourceName.ifBlank { outcome.source.bookSourceUrl },
                        sourceUrl = outcome.source.bookSourceUrl,
                        status = outcome.status,
                        message = outcome.message,
                        fetchedChapters = outcome.candidates.size,
                        failedChapters = outcome.failedChapters
                    )
                )
                outcome.candidates.forEach { candidate ->
                    candidatesByChapter.getOrPut(candidate.targetChapterIndex) { ArrayList() }
                        .add(candidate)
                }
            }
        }

        val results = targets.mapNotNull { target ->
            val current = currentByIndex.getValue(target.index)
            val currentSnapshot = snapshot(current)
            if (target.index in completedTargets.map(BookChapter::index).toSet() &&
                options.onlyIncomplete
            ) {
                return@mapNotNull MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "skipped_complete",
                    message = "现有缓存正文已可读且完整，跳过；如需对比替换请设置 only_incomplete=false",
                    current = currentSnapshot,
                    selected = null,
                    candidates = emptyList(),
                    candidateCount = 0,
                    saved = false,
                    revisionId = null
                )
            }
            val rawCandidates = candidatesByChapter[target.index].orEmpty()
            if (rawCandidates.isEmpty()) {
                return@mapNotNull MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "no_candidate",
                    message = "没有从已启用文本源找到该章的可读正文",
                    current = currentSnapshot,
                    selected = null,
                    candidates = emptyList(),
                    candidateCount = 0,
                    saved = false,
                    revisionId = null
                )
            }
            val scored = scoreCandidates(rawCandidates)
            val reports = scored.sortedWith(compareByDescending<ScoredChapterCandidate> { it.score.qualityScore }
                .thenByDescending { it.score.clusterSize }
                .thenByDescending { it.score.nonSpaceChars })
                .map { it.toReport() }
            val best = pickBest(scored)
            if (best == null || best.score.verdict == "REJECT" || !isSelectable(best.score)) {
                return@mapNotNull MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "no_candidate",
                    message = "候选正文均未达到可读或质量阈值，未写入",
                    current = currentSnapshot,
                    selected = null,
                    candidates = reports.take(5),
                    candidateCount = scored.size,
                    saved = false,
                    revisionId = null
                )
            }
            val bestReport = best.toReport()
            val currentEval = current.evaluation
            val shouldWrite = decideWrite(
                current = currentEval,
                currentRaw = current.raw,
                best = best,
                options = options
            )
            if (!shouldWrite) {
                return@mapNotNull MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "no_change",
                    message = "现有正文已可读且候选未明显更优",
                    current = currentSnapshot,
                    selected = bestReport,
                    candidates = reports.take(5),
                    candidateCount = scored.size,
                    saved = false,
                    revisionId = null
                )
            }
            if (!options.write) {
                return@mapNotNull MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "would_write",
                    message = "已选出最佳候选，预览模式未写入",
                    current = currentSnapshot,
                    selected = bestReport,
                    candidates = reports.take(5),
                    candidateCount = scored.size,
                    saved = false,
                    revisionId = null
                )
            }
            try {
                val saveResult = ChapterContentEditService.save(
                    book = book,
                    chapter = target,
                    newContent = best.raw.content,
                    source = "multi_source_complete",
                    note = "多源补全：${bestReport.sourceName} " +
                        "(${bestReport.qualityScore}/${bestReport.verdict}, " +
                        "cluster=${bestReport.clusterId}, chars=${bestReport.nonSpaceChars})",
                    expectedSha256 = current.sha,
                    backup = true
                )
                MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = if (saveResult.saved) "written" else if (saveResult.changed) "write_failed" else "no_change",
                    message = if (saveResult.saved) "已写入最佳候选并备份旧正文" else "正文未写入",
                    current = currentSnapshot,
                    selected = bestReport,
                    candidates = reports.take(5),
                    candidateCount = scored.size,
                    saved = saveResult.saved,
                    revisionId = saveResult.revisionId
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                MultiSourceChapterResult(
                    chapterIndex = target.index,
                    chapterTitle = target.title,
                    chapterUrl = target.url,
                    action = "write_failed",
                    message = e.localizedMessage ?: e.javaClass.simpleName,
                    current = currentSnapshot,
                    selected = bestReport,
                    candidates = reports.take(5),
                    candidateCount = scored.size,
                    saved = false,
                    revisionId = null
                )
            }
        }
        MultiSourceCompletionReport(
            results = results,
            sourceReports = sourceReports,
            sourceCount = sourceCount,
            elapsedMs = System.currentTimeMillis() - startedAt,
            warnings = warnings
        )
    }

    private fun selectSources(book: Book, limit: Int): List<BookSource> {
        val selected = LinkedHashMap<String, BookSource>()
        fun add(source: BookSource?) {
            if (source == null || selected.size >= limit) return
            if (!source.enabled || source.bookSourceType != 0) return
            if (source.bookSourceUrl.isBlank()) return
            selected.putIfAbsent(source.bookSourceUrl, source)
        }
        // 1. 当前书籍原书源：最确定包含该书目录与章节。
        if (book.origin.isNotBlank()) {
            add(runCatching { appDb.bookSourceDao.getBookSource(book.origin) }.getOrNull())
        }
        // 2. 搜索缓存里已验证有该书的候选源。
        runCatching { appDb.searchBookDao.getEnabledByNameAuthor(book.name, book.author) }
            .getOrDefault(emptyList())
            .forEach { candidate ->
                if (candidate.origin.isNotBlank()) {
                    add(runCatching { appDb.bookSourceDao.getBookSource(candidate.origin) }.getOrNull())
                }
            }
        // 3. 其余已启用文本源按 customOrder 补足数量。
        if (selected.size < limit) {
            appDb.bookSourceDao.allTextEnabledPart.asSequence()
                .mapNotNull { part -> runCatching { part.getBookSource() }.getOrNull() }
                .forEach(::add)
        }
        return selected.values.toList()
    }

    private data class CurrentContent(
        val raw: String?,
        val sha: String?,
        val evaluation: ChapterScoreOutput?
    )

    private fun isCompleteCurrent(eval: ChapterScoreOutput, minCompleteChars: Int): Boolean {
        val suspicious = "possible_anti_crawl_or_incomplete" in eval.flags ||
            "html_or_site_error_page" in eval.flags ||
            "garbled_replacement_chars" in eval.flags ||
            "anti_crawl_image_slots" in eval.flags ||
            "source_inline_markup" in eval.flags
        return eval.readable && !suspicious && eval.nonSpaceChars >= minCompleteChars
    }

    private fun snapshot(current: CurrentContent): MultiSourceCurrentSnapshot {
        return MultiSourceCurrentSnapshot(
            exists = current.raw != null,
            chars = current.raw?.length ?: 0,
            nonSpaceChars = current.evaluation?.nonSpaceChars ?: 0,
            sha256 = current.sha,
            readable = current.evaluation?.readable == true,
            flags = current.evaluation?.flags.orEmpty(),
            qualityScore = current.evaluation?.qualityScore ?: 0,
            verdict = current.evaluation?.verdict ?: "REJECT"
        )
    }

    private fun scoreCandidates(rawCandidates: List<RawChapterCandidate>): List<ScoredChapterCandidate> {
        val inputs = rawCandidates.mapIndexed { index, raw ->
            ChapterScoreInput(
                id = "$index:${raw.sourceOrder}:${raw.matchedChapter.url}",
                content = raw.content,
                matchType = raw.matchType
            )
        }
        val outputs = ChapterQualityScorer.score(inputs).associateBy(ChapterScoreOutput::id)
        return rawCandidates.mapIndexed { index, raw ->
            val id = "$index:${raw.sourceOrder}:${raw.matchedChapter.url}"
            val score = outputs.getValue(id)
            ScoredChapterCandidate(
                raw = raw,
                score = score,
                contentSha256 = ChapterContentEditService.sha256(raw.content),
                contentChars = raw.content.length
            )
        }
    }

    private fun isSelectable(score: ChapterScoreOutput): Boolean {
        if (!score.readable) return false
        if (score.verdict == "REJECT") return false
        return "possible_anti_crawl_or_incomplete" !in score.flags &&
            "html_or_site_error_page" !in score.flags &&
            "garbled_replacement_chars" !in score.flags &&
            "anti_crawl_image_slots" !in score.flags &&
            "source_inline_markup" !in score.flags
    }

    private fun pickBest(candidates: List<ScoredChapterCandidate>): ScoredChapterCandidate? {
        return candidates.filter { isSelectable(it.score) }
            .sortedWith(
                compareByDescending<ScoredChapterCandidate> { it.score.qualityScore }
                    .thenByDescending { it.score.clusterSize }
                    .thenByDescending { it.score.nonSpaceChars }
                    .thenBy { it.raw.sourceOrder }
            )
            .firstOrNull()
    }

    private fun decideWrite(
        current: ChapterScoreOutput?,
        currentRaw: String?,
        best: ScoredChapterCandidate,
        options: MultiSourceChapterOptions
    ): Boolean {
        if (currentRaw == null || current == null || !current.readable) return true
        if (options.forceReplace) return true
        val currentSuspicious = "possible_anti_crawl_or_incomplete" in current.flags ||
            "html_or_site_error_page" in current.flags ||
            "garbled_replacement_chars" in current.flags ||
            "anti_crawl_image_slots" in current.flags ||
            "source_inline_markup" in current.flags
        if (currentSuspicious && best.score.verdict == "PASS") return true
        if (best.score.nonSpaceChars >= max(1, current.nonSpaceChars * 6 / 5) &&
            best.score.verdict == "PASS"
        ) return true
        return best.score.qualityScore > current.qualityScore + 5
    }

    private fun ScoredChapterCandidate.toReport(): MultiSourceCandidateReport {
        val preview = ChapterQualityScorer.plainText(raw.content).trim()
            .let { if (it.length <= 300) it else it.take(300) + "…" }
        return MultiSourceCandidateReport(
            sourceOrder = raw.sourceOrder,
            sourceUrl = raw.source.bookSourceUrl,
            sourceName = raw.source.bookSourceName.ifBlank { raw.source.bookSourceUrl },
            matchedBookUrl = raw.matchedBook.bookUrl,
            matchedChapterUrl = raw.matchedChapter.url,
            matchedChapterIndex = raw.matchedChapter.index,
            matchedChapterTitle = raw.matchedChapter.title,
            matchType = raw.matchType,
            contentChars = contentChars,
            nonSpaceChars = score.nonSpaceChars,
            contentSha256 = contentSha256,
            flags = score.flags,
            qualityScore = score.qualityScore,
            verdict = score.verdict,
            clusterId = score.clusterId,
            clusterSize = score.clusterSize,
            consensusSimilarity = score.consensusSimilarity,
            contentPreview = preview
        )
    }

    private suspend fun fetchSource(
        source: BookSource,
        order: Int,
        book: Book,
        targets: List<BookChapter>
    ): SourceFetchOutcome {
        val matched = try {
            WebBook.preciseSearchAwait(source, book.name, book.author).getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            return SourceFetchOutcome(order, source, "search_error", e.localizedMessage ?: "搜索失败")
        } ?: return SourceFetchOutcome(order, source, "no_match", "精确搜索未匹配同书")
        if (matched.tocUrl.isEmpty()) {
            try {
                WebBook.getBookInfoAwait(source, matched)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                return SourceFetchOutcome(order, source, "book_info_error", e.localizedMessage ?: "获取详情失败")
            }
        }
        val toc = try {
            WebBook.getChapterListAwait(source, matched).getOrThrow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            return SourceFetchOutcome(order, source, "toc_error", e.localizedMessage ?: "获取目录失败")
        }
        if (toc.isEmpty()) return SourceFetchOutcome(order, source, "toc_empty", "目录为空")
        val candidates = ArrayList<RawChapterCandidate>()
        var failedChapters = 0
        var lastError = ""
        for (target in targets) {
            currentCoroutineContext().ensureActive()
            val resolved = resolveCandidateChapter(target, toc, book.totalChapterNum)
                ?: continue
            val matchedChapter = toc[resolved.first]
            val nextChapterUrl = toc.getOrNull(resolved.first + 1)?.url
            val content = try {
                WebBook.getContentAwait(
                    bookSource = source,
                    book = matched,
                    bookChapter = matchedChapter,
                    nextChapterUrl = nextChapterUrl,
                    needSave = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                failedChapters++
                lastError = e.localizedMessage ?: e.javaClass.simpleName
                continue
            }
            if (content.isBlank()) {
                failedChapters++
                lastError = "正文为空"
                continue
            }
            candidates.add(
                RawChapterCandidate(
                    targetChapterIndex = target.index,
                    sourceOrder = order,
                    source = source,
                    matchedBook = matched,
                    matchedChapter = matchedChapter,
                    matchType = resolved.second,
                    content = content
                )
            )
        }
        return when {
            candidates.isNotEmpty() -> SourceFetchOutcome(
                order, source, "ok", "命中 ${candidates.size} 章", candidates, failedChapters
            )
            failedChapters > 0 -> SourceFetchOutcome(
                order, source, "content_error", lastError.ifBlank { "正文获取失败" },
                failedChapters = failedChapters
            )
            else -> SourceFetchOutcome(order, source, "no_chapter_match", "目录中未匹配到目标章节")
        }
    }

    private fun resolveCandidateChapter(
        target: BookChapter,
        toc: List<BookChapter>,
        totalChapterNum: Int
    ): Pair<Int, String>? {
        if (toc.isEmpty()) return null
        val targetTitle = normalizeTitle(target.title)
        val targetNum = chapterNumber(target.title)

        // 1) 标题完全一致优先
        if (targetTitle.isNotEmpty()) {
            val exact = toc.indices.filter { normalizeTitle(toc[it].title) == targetTitle }
            if (exact.isNotEmpty()) {
                val idx = if (target.index in exact) target.index else exact.first()
                val candidateNum = chapterNumber(toc[idx].title)
                if (targetNum == null || candidateNum == null || targetNum == candidateNum) {
                    return idx to "title_exact"
                }
            }
        }

        // 2) 有明确章节号时必须先对齐章节号，禁止仅凭书名相似匹配到其它章
        if (targetNum != null) {
            val numbered = toc.indices.filter { chapterNumber(toc[it].title) == targetNum }
            if (numbered.isNotEmpty()) {
                val idx = if (target.index in numbered) {
                    target.index
                } else {
                    numbered.maxByOrNull {
                        titleSimilarity(targetTitle, normalizeTitle(toc[it].title))
                    }!!
                }
                val similarity = titleSimilarity(targetTitle, normalizeTitle(toc[idx].title))
                return when {
                    numbered.size == 1 -> idx to "chapter_number"
                    target.index in numbered -> idx to "chapter_number_index"
                    similarity >= 0.6 -> idx to "chapter_number_title"
                    else -> null
                }
            }
            // 目录里存在带章节号的条目，却没有任何同号条目：说明章节缺失或编号口径不同，直接判无匹配
            if (toc.any { chapterNumber(it.title) != null }) {
                return null
            }
            // 目录完全无章节号时，只允许索引对齐且标题高度相近
            if (target.index in toc.indices && isSizeAligned(toc.size, totalChapterNum)) {
                val similarity = titleSimilarity(targetTitle, normalizeTitle(toc[target.index].title))
                if (targetTitle.isNotEmpty() && similarity >= 0.85) {
                    return target.index to "index_aligned_title"
                }
            }
            return null
        }

        // 3) 目标没有可解析的章节号：仅允许索引对齐 + 目录规模接近 + 标题高度相近
        if (target.index in toc.indices && isSizeAligned(toc.size, totalChapterNum)) {
            val candidateTitle = normalizeTitle(toc[target.index].title)
            val similarity = titleSimilarity(targetTitle, candidateTitle)
            if (targetTitle.isNotEmpty() && similarity >= 0.85) {
                return target.index to "index_aligned_title"
            }
            if (targetTitle.isEmpty() && chapterNumber(toc[target.index].title) == null) {
                return target.index to "index_aligned"
            }
        }
        return null
    }

    private fun isSizeAligned(tocSize: Int, totalChapterNum: Int): Boolean {
        return abs(tocSize - totalChapterNum) <= max(3, totalChapterNum / 50)
    }

    private fun titleSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return bigramSimilarity(a, b)
    }

    private fun normalizeTitle(title: String): String {
        return titleNoiseRegex.replace(StringUtils.fullToHalf(title), "").lowercase()
    }

    private fun chapterNumber(title: String): Int? {
        val normalized = StringUtils.fullToHalf(title).replace(Regex("\\s+"), "")
        val match = chapterNumberRegex.find(normalized) ?: return null
        val number = StringUtils.stringToInt(match.groupValues[1])
        return number.takeIf { it >= 0 }
    }

    private fun bigramSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val setA = (0 until a.length - 1).mapTo(HashSet()) { a.substring(it, it + 2) }
        val setB = (0 until b.length - 1).mapTo(HashSet()) { b.substring(it, it + 2) }
        if (setA.isEmpty() || setB.isEmpty()) return 0.0
        val intersection = setA.count { it in setB }
        val union = setA.size + setB.size - intersection
        return if (union == 0) 0.0 else intersection.toDouble() / union
    }

    fun MultiSourceChapterResult.toMcpMap(): Map<String, Any?> {
        return mapOf(
            "chapter_index" to chapterIndex,
            "chapter_title" to chapterTitle,
            "chapter_url" to chapterUrl,
            "action" to action,
            "message" to message,
            "saved" to saved,
            "revision_id" to revisionId,
            "candidate_count" to candidateCount,
            "current" to mapOf(
                "exists" to current.exists,
                "chars" to current.chars,
                "non_space_chars" to current.nonSpaceChars,
                "sha256" to current.sha256,
                "readable" to current.readable,
                "flags" to current.flags,
                "quality_score" to current.qualityScore,
                "verdict" to current.verdict
            ),
            "selected" to selected?.let { it.toMcpMap() },
            "candidates" to candidates.map { it.toMcpMap() }
        )
    }

    fun MultiSourceCandidateReport.toMcpMap(): Map<String, Any?> {
        return mapOf(
            "source_order" to sourceOrder,
            "source_url" to sourceUrl,
            "source_name" to sourceName,
            "matched_book_url" to matchedBookUrl,
            "matched_chapter_url" to matchedChapterUrl,
            "matched_chapter_index" to matchedChapterIndex,
            "matched_chapter_title" to matchedChapterTitle,
            "match_type" to matchType,
            "content_chars" to contentChars,
            "non_space_chars" to nonSpaceChars,
            "content_sha256" to contentSha256,
            "flags" to flags,
            "quality_score" to qualityScore,
            "verdict" to verdict,
            "cluster_id" to clusterId,
            "cluster_size" to clusterSize,
            "consensus_similarity" to consensusSimilarity,
            "content_preview" to contentPreview
        )
    }

    fun MultiSourceCompletionReport.toMcpMap(): Map<String, Any?> {
        return mapOf(
            "elapsed_ms" to elapsedMs,
            "source_count" to sourceCount,
            "warnings" to warnings,
            "source_reports" to sourceReports.map {
                mapOf(
                    "source_order" to it.sourceOrder,
                    "source_name" to it.sourceName,
                    "source_url" to it.sourceUrl,
                    "status" to it.status,
                    "message" to it.message,
                    "fetched_chapters" to it.fetchedChapters,
                    "failed_chapters" to it.failedChapters
                )
            },
            "results" to results.map { it.toMcpMap() }
        )
    }
}
