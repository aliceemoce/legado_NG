package io.legado.app.help.book

import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.model.ReadBook
import io.legado.app.utils.FileUtils
import io.legado.app.utils.externalFiles
import io.legado.app.utils.postEvent
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import splitties.init.appCtx
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class ChapterTextEdit(
    val find: String,
    val replace: String,
    val replaceAll: Boolean = false
)

data class ChapterTextEditResult(
    val content: String,
    val applied: Int,
    val details: List<Map<String, Any?>>
)

object ChapterTextEdits {
    fun apply(base: String, edits: List<ChapterTextEdit>): ChapterTextEditResult {
        require(edits.isNotEmpty()) { "edits 不能为空" }
        var current = base
        val details = ArrayList<Map<String, Any?>>(edits.size)
        edits.forEachIndexed { index, edit ->
            require(edit.find.isNotEmpty()) { "edits[$index].old 不能为空" }
            val first = current.indexOf(edit.find)
            require(first >= 0) { "edits[$index] 未找到匹配原文：${brief(edit.find)}" }
            val second = current.indexOf(edit.find, first + edit.find.length)
            if (!edit.replaceAll) {
                require(second < 0) {
                    "edits[$index] 匹配到多处，请补充更长上下文或设置 replace_all=true：${brief(edit.find)}"
                }
            }
            val occurrences = if (edit.replaceAll) {
                Regex(Regex.escape(edit.find)).findAll(current).count()
            } else {
                1
            }
            current = if (edit.replaceAll) {
                current.replace(edit.find, edit.replace)
            } else {
                current.replaceRange(first, first + edit.find.length, edit.replace)
            }
            details.add(
                mapOf(
                    "index" to index,
                    "occurrences" to occurrences,
                    "old_chars" to edit.find.length,
                    "new_chars" to edit.replace.length
                )
            )
        }
        return ChapterTextEditResult(current, edits.size, details)
    }

    private fun brief(text: String): String {
        val compact = text.replace(Regex("\\s+"), " ").trim()
        return if (compact.length <= 40) compact else compact.take(40) + "…"
    }
}

data class ChapterSaveResult(
    val bookUrl: String,
    val chapterIndex: Int,
    val chapterUrl: String,
    val chapterTitle: String,
    val saved: Boolean,
    val changed: Boolean,
    val dryRun: Boolean,
    val deleted: Boolean,
    val oldContent: String?,
    val newContent: String?,
    val oldSha256: String?,
    val newSha256: String?,
    val oldChars: Int,
    val newChars: Int,
    val revisionId: String?,
    val appliedEdits: Int,
    val warnings: List<String> = emptyList()
)

data class ChapterRevisionSummary(
    val revisionId: String,
    val createdAt: Long,
    val action: String,
    val source: String,
    val note: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val oldExists: Boolean,
    val oldChars: Int,
    val oldSha256: String?,
    val newChars: Int,
    val newSha256: String?
)

internal data class ChapterRevisionRecord(
    val summary: ChapterRevisionSummary,
    val oldContent: String?
)

object ChapterContentEditService {
    const val MAX_CONTENT_CHARS = 1_000_000
    private const val MAX_REVISION_CHARS = 2_000_000
    private const val REVISION_DIR = "chapter_edits"

    fun sha256(text: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    fun listRevisions(book: Book, chapter: BookChapter, limit: Int = 20): List<ChapterRevisionSummary> {
        val dir = revisionDir(book, chapter)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            .orEmpty()
            .sortedByDescending { it.name }
            .mapNotNull { file -> runCatching { readRevision(file).summary }.getOrNull() }
            .take(limit.coerceIn(1, 100))
    }

    internal fun loadRevision(book: Book, chapter: BookChapter, revisionId: String): ChapterRevisionRecord? {
        val normalized = revisionId.trim()
        if (normalized.isEmpty()) return null
        val dir = revisionDir(book, chapter)
        if (!dir.isDirectory) return null
        val file = File(dir, "$normalized.json").takeIf { it.isFile }
            ?: dir.listFiles { item -> item.isFile && item.name.endsWith("_$normalized.json") }
                .orEmpty()
                .firstOrNull()
            ?: return null
        return runCatching { readRevision(file) }.getOrNull()
    }

    suspend fun save(
        book: Book,
        chapter: BookChapter,
        newContent: String,
        source: String = "mcp",
        note: String? = null,
        expectedSha256: String? = null,
        dryRun: Boolean = false,
        backup: Boolean = true
    ): ChapterSaveResult {
        require(newContent.isNotEmpty()) { "新正文不能为空" }
        require(newContent.length <= MAX_CONTENT_CHARS) { "新正文过长，最多 $MAX_CONTENT_CHARS 字符" }
        require(!book.isEpub) { "EPUB 章节正文受排版映射约束，当前章节编辑仅支持在线文本/本地文本" }
        val freshChapter = freshChapter(book, chapter)
        var result: ChapterSaveResult? = null
        withChapterCachePublication(book.bookUrl) {
            val oldContent = BookHelp.getContent(book, freshChapter)
            val oldSha = oldContent?.let(::sha256)
            val expected = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (expected != null) {
                if (oldSha == null) {
                    throw IllegalArgumentException("当前章节没有缓存正文，无法匹配 expected_sha256")
                }
                require(oldSha == expected) {
                    "正文已变化：expected_sha256=$expected，当前=$oldSha。请重新读取章节后再修改"
                }
            }
            val newSha = sha256(newContent)
            val changed = oldContent != newContent
            if (dryRun || !changed) {
                result = buildResult(
                    book, freshChapter, saved = false, changed = changed, dryRun = dryRun,
                    deleted = false, oldContent = oldContent, newContent = newContent,
                    oldSha = oldSha, newSha = newSha, revisionId = null, appliedEdits = 0,
                    warnings = if (!changed) listOf("新正文与当前正文完全一致，未写入") else emptyList()
                )
                return@withChapterCachePublication
            }
            val revisionId = if (backup) {
                writeRevision(
                    book = book,
                    chapter = freshChapter,
                    oldContent = oldContent,
                    newContentSha = newSha,
                    newChars = newContent.length,
                    source = source,
                    note = note,
                    action = "edit"
                )
            } else {
                null
            }
            try {
                BookHelp.saveText(book, freshChapter, newContent)
                postEvent(EventBus.SAVE_CONTENT, Pair(book, freshChapter))
            } catch (e: Throwable) {
                if (revisionId != null) deleteRevisionFile(book, freshChapter, revisionId)
                throw e
            }
            result = buildResult(
                book, freshChapter, saved = true, changed = true, dryRun = false,
                deleted = false, oldContent = oldContent, newContent = newContent,
                oldSha = oldSha, newSha = newSha, revisionId = revisionId, appliedEdits = 0
            )
        }
        val outcome = requireNotNull(result)
        if (outcome.saved) refreshReader(book)
        return outcome
    }

    suspend fun restore(
        book: Book,
        chapter: BookChapter,
        revisionId: String? = null,
        dryRun: Boolean = false,
        source: String = "mcp"
    ): ChapterSaveResult {
        require(!book.isEpub) { "EPUB 章节正文受排版映射约束，当前章节编辑仅支持在线文本/本地文本" }
        val freshChapter = freshChapter(book, chapter)
        val record = if (revisionId.isNullOrBlank()) {
            listRevisions(book, freshChapter, limit = 1).firstOrNull()
                ?.let { loadRevision(book, freshChapter, it.revisionId) }
        } else {
            loadRevision(book, freshChapter, revisionId)
        } ?: throw IllegalArgumentException("未找到可回滚的章节修订记录")
        if (record.summary.oldExists && record.oldContent != null) {
            val saved = save(
                book = book,
                chapter = freshChapter,
                newContent = record.oldContent,
                source = "restore:$source",
                note = "回滚到版本 ${record.summary.revisionId}",
                dryRun = dryRun
            )
            return saved.copy(appliedEdits = 0)
        }
        var result: ChapterSaveResult? = null
        withChapterCachePublication(book.bookUrl) {
            val oldContent = BookHelp.getContent(book, freshChapter)
            val oldSha = oldContent?.let(::sha256)
            if (oldContent == null) {
                result = buildResult(
                    book, freshChapter, saved = false, changed = false, dryRun = dryRun,
                    deleted = false, oldContent = null, newContent = null,
                    oldSha = null, newSha = null, revisionId = null, appliedEdits = 0,
                    warnings = listOf("当前章节正文已经为空，无需回滚")
                )
                return@withChapterCachePublication
            }
            if (dryRun) {
                result = buildResult(
                    book, freshChapter, saved = false, changed = true, dryRun = true,
                    deleted = true, oldContent = oldContent, newContent = null,
                    oldSha = oldSha, newSha = null, revisionId = null, appliedEdits = 0
                )
                return@withChapterCachePublication
            }
            val newRevision = writeRevision(
                book = book,
                chapter = freshChapter,
                oldContent = oldContent,
                newContentSha = null,
                newChars = 0,
                source = "restore:$source",
                note = "回滚到空缓存（版本 ${record.summary.revisionId}）",
                action = "restore_delete"
            )
            try {
                BookHelp.delContent(book, freshChapter)
                postEvent(EventBus.SAVE_CONTENT, Pair(book, freshChapter))
            } catch (e: Throwable) {
                deleteRevisionFile(book, freshChapter, newRevision)
                throw e
            }
            result = buildResult(
                book, freshChapter, saved = true, changed = true, dryRun = false,
                deleted = true, oldContent = oldContent, newContent = null,
                oldSha = oldSha, newSha = null, revisionId = newRevision, appliedEdits = 0
            )
        }
        val outcome = requireNotNull(result)
        if (outcome.saved) refreshReader(book)
        return outcome
    }

    private fun freshChapter(book: Book, chapter: BookChapter): BookChapter {
        return appDb.bookChapterDao.getChapterByUrl(book.bookUrl, chapter.url)
            ?: appDb.bookChapterDao.getChapter(book.bookUrl, chapter.index)
            ?: chapter
    }

    private fun buildResult(
        book: Book,
        chapter: BookChapter,
        saved: Boolean,
        changed: Boolean,
        dryRun: Boolean,
        deleted: Boolean,
        oldContent: String?,
        newContent: String?,
        oldSha: String?,
        newSha: String?,
        revisionId: String?,
        appliedEdits: Int,
        warnings: List<String> = emptyList()
    ): ChapterSaveResult {
        return ChapterSaveResult(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            chapterUrl = chapter.url,
            chapterTitle = chapter.title,
            saved = saved,
            changed = changed,
            dryRun = dryRun,
            deleted = deleted,
            oldContent = oldContent,
            newContent = newContent,
            oldSha256 = oldSha,
            newSha256 = newSha,
            oldChars = oldContent?.length ?: 0,
            newChars = newContent?.length ?: 0,
            revisionId = revisionId,
            appliedEdits = appliedEdits,
            warnings = warnings
        )
    }

    private fun refreshReader(book: Book) {
        runCatching {
            if (ReadBook.book?.bookUrl == book.bookUrl) {
                ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
            }
        }
    }

    private fun revisionDir(book: Book, chapter: BookChapter): File {
        return File(
            FileUtils.getPath(appCtx.externalFiles, REVISION_DIR, book.getFolderName()),
            sha256(chapter.url)
        )
    }

    private fun writeRevision(
        book: Book,
        chapter: BookChapter,
        oldContent: String?,
        newContentSha: String?,
        newChars: Int,
        source: String,
        note: String?,
        action: String
    ): String {
        val oldText = oldContent.orEmpty()
        require(oldText.length <= MAX_REVISION_CHARS) { "旧正文过长，无法备份" }
        val createdAt = System.currentTimeMillis()
        val revisionId = "$createdAt-${UUID.randomUUID().toString().take(6)}"
        val dir = revisionDir(book, chapter)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("无法创建章节修订目录：${dir.absolutePath}")
        }
        val json = JSONObject()
            .put("version", 1)
            .put("revision_id", revisionId)
            .put("created_at", createdAt)
            .put("book_url", book.bookUrl)
            .put("book_name", book.name)
            .put("chapter_url", chapter.url)
            .put("chapter_index", chapter.index)
            .put("chapter_title", chapter.title)
            .put("source", source)
            .put("note", note.orEmpty())
            .put("action", action)
            .put("old_exists", oldContent != null)
            .put("old_content", oldContent ?: JSONObject.NULL)
            .put("old_sha256", oldContent?.let(::sha256) ?: JSONObject.NULL)
            .put("old_chars", oldContent?.length ?: 0)
            .put("new_content_sha256", newContentSha ?: JSONObject.NULL)
            .put("new_chars", newChars)
        val file = File(dir, "$revisionId.json")
        val temp = File(dir, "$revisionId.json.tmp")
        temp.writeText(json.toString())
        if (!temp.renameTo(file)) {
            file.writeText(json.toString())
            temp.delete()
        }
        return revisionId
    }

    private fun readRevision(file: File): ChapterRevisionRecord {
        val json = JSONObject(file.readText())
        val oldExists = json.optBoolean("old_exists", false)
        val oldContent = if (oldExists && !json.isNull("old_content")) {
            val value = json.optString("old_content")
            if (value.length > MAX_REVISION_CHARS) {
                throw IllegalArgumentException("修订正文过大")
            }
            value
        } else {
            null
        }
        return ChapterRevisionRecord(
            summary = ChapterRevisionSummary(
                revisionId = json.getString("revision_id"),
                createdAt = json.optLong("created_at"),
                action = json.optString("action"),
                source = json.optString("source"),
                note = json.optString("note"),
                chapterIndex = json.optInt("chapter_index"),
                chapterTitle = json.optString("chapter_title"),
                oldExists = oldExists,
                oldChars = json.optInt("old_chars"),
                oldSha256 = json.optStringOrNull("old_sha256"),
                newChars = json.optInt("new_chars"),
                newSha256 = json.optStringOrNull("new_content_sha256")
            ),
            oldContent = oldContent
        )
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotEmpty() }
    }

    private fun deleteRevisionFile(book: Book, chapter: BookChapter, revisionId: String) {
        runCatching {
            File(revisionDir(book, chapter), "$revisionId.json").delete()
        }
    }
}
