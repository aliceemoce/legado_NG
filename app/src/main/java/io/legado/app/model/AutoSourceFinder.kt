package io.legado.app.model

import androidx.room.withTransaction
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.help.ContentReadability
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ReaderSceneIllustrations
import io.legado.app.help.book.ReaderScenePreferences
import io.legado.app.help.book.removeType
import io.legado.app.help.config.AppConfig
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.mapParallelSafe
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class AutoSourceMatch(
    val book: Book,
    val toc: List<BookChapter>,
)

/**
 * 复用单本自动换源的候选书源验证规则：搜索、取目录、抓目标章节正文，
 * 只有通过 ContentReadability 校验才认为该源可用。
 * 不再命中第一个可读源就停止：先过滤明显缺章的源，再在短暂观察窗口内选择目录最完整的源。
 */
object AutoSourceFinder {
    const val DEFAULT_TIMEOUT_MS = 180_000L
    private const val BEST_GRACE_MS = 25_000L
    private const val MAX_GRACE_MS = 60_000L

    suspend fun find(
        oldBook: Book,
        excludedOrigins: Set<String> = setOf(oldBook.origin),
        failedChapter: BookChapter? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): AutoSourceMatch? = coroutineScope {
        val allSources = appDb.bookSourceDao.allTextEnabledPart
        if (allSources.isEmpty()) return@coroutineScope null
        val expectedChapters = maxOf(oldBook.totalChapterNum, oldBook.durChapterIndex + 1, 1)
        val concurrency = AppConfig.threadCount.coerceAtLeast(1)
        val channel = Channel<AutoSourceMatch>(Channel.UNLIMITED)
        val producer = launch {
            flow {
                for (part in allSources) {
                    currentCoroutineContext().ensureActive()
                    val source = part.getBookSource() ?: continue
                    if (source.bookSourceUrl in excludedOrigins) continue
                    emit(source)
                }
            }.mapParallelSafe(concurrency) { source ->
                findReadableSource(source, oldBook, failedChapter)
            }.filterNotNull().collect { channel.send(it) }
        }
        var bestAcceptable: AutoSourceMatch? = null
        var bestAny: AutoSourceMatch? = null
        var firstCandidateAt = 0L
        var lastImproveAt = 0L
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (true) {
                val now = System.currentTimeMillis()
                val graceEnd = if (firstCandidateAt == 0L) deadline else
                    minOf(deadline, lastImproveAt + BEST_GRACE_MS, firstCandidateAt + MAX_GRACE_MS)
                val wait = graceEnd - now
                if (wait <= 0) break
                val result = withTimeoutOrNull(wait) { channel.receiveCatching() } ?: break
                if (result.isClosed) break
                val match = result.getOrNull() ?: break
                if (firstCandidateAt == 0L) firstCandidateAt = System.currentTimeMillis()
                if (bestAny == null || match.toc.size > bestAny.toc.size) {
                    bestAny = match
                    lastImproveAt = System.currentTimeMillis()
                }
                val improved = match.toc.size >= expectedChapters &&
                    (bestAcceptable == null || match.toc.size > bestAcceptable.toc.size)
                if (improved) {
                    bestAcceptable = match
                    lastImproveAt = System.currentTimeMillis()
                }
            }
        } finally {
            producer.cancel()
            channel.close()
        }
        // 优先达到原书章节数的可读源；没有更完整的源时才退回当前可读的最大源
        bestAcceptable ?: bestAny
    }

    private suspend fun findReadableSource(
        source: BookSource,
        oldBook: Book,
        failedChapter: BookChapter?,
    ): AutoSourceMatch? {
        val book = WebBook.preciseSearchAwait(source, oldBook.name, oldBook.author).getOrThrow()
        if (book.tocUrl.isEmpty()) {
            WebBook.getBookInfoAwait(source, book)
        }
        val toc = WebBook.getChapterListAwait(source, book).getOrThrow()
        if (toc.isEmpty()) return null
        val targetIndex = if (failedChapter != null) {
            BookHelp.getDurChapter(
                failedChapter.index,
                failedChapter.title,
                toc,
                oldBook.totalChapterNum
            )
        } else {
            BookHelp.getDurChapter(oldBook, toc)
        }
        val chapter = toc.getOrNull(targetIndex) ?: return null
        val content = WebBook.getContentAwait(
            bookSource = source,
            book = book,
            bookChapter = chapter,
            nextChapterUrl = toc.getOrNull(chapter.index + 1)?.url
        )
        if (!ContentReadability.isReadable(content)) return null
        return AutoSourceMatch(book, toc)
    }

    suspend fun switchBook(oldBook: Book, match: AutoSourceMatch): Book {
        val newBook = match.book
        oldBook.migrateTo(newBook, match.toc)
        ReaderSceneIllustrations.inherit(oldBook.bookUrl, newBook.bookUrl, match.toc)
        ReaderScenePreferences.inherit(oldBook, newBook)
        newBook.removeType(BookType.updateError)
        appDb.withTransaction {
            appDb.bookDao.delete(oldBook)
            appDb.bookDao.insert(newBook)
            appDb.bookChapterDao.insert(*match.toc.toTypedArray())
        }
        if (ReadBook.book?.bookUrl == oldBook.bookUrl) {
            ReadBook.resetData(newBook)
            ReadBook.bookSource = appDb.bookSourceDao.getBookSource(newBook.origin)
            ReadBook.loadContent(resetPageOffset = false)
        }
        return newBook
    }
}
