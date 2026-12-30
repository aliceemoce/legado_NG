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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeoutOrNull

data class AutoSourceMatch(
    val book: Book,
    val toc: List<BookChapter>,
)

/**
 * 复用单本自动换源的候选书源验证规则：搜索、取目录、抓目标章节正文，
 * 只有通过 ContentReadability 校验才认为该源可用。
 */
object AutoSourceFinder {
    const val DEFAULT_TIMEOUT_MS = 180_000L

    suspend fun find(
        oldBook: Book,
        excludedOrigins: Set<String> = setOf(oldBook.origin),
        failedChapter: BookChapter? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): AutoSourceMatch? {
        val allSources = appDb.bookSourceDao.allTextEnabledPart
        if (allSources.isEmpty()) return null
        val concurrency = AppConfig.threadCount.coerceAtLeast(1)
        return withTimeoutOrNull(timeoutMs) {
            flow {
                for (part in allSources) {
                    currentCoroutineContext().ensureActive()
                    val source = part.getBookSource() ?: continue
                    if (source.bookSourceUrl in excludedOrigins) continue
                    emit(source)
                }
            }.mapParallelSafe(concurrency) { source ->
                findReadableSource(source, oldBook, failedChapter)
            }.filterNotNull()
                .take(1)
                .firstOrNull()
        }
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
        val chapter = toc.getOrElse(targetIndex) { toc.last() }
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
