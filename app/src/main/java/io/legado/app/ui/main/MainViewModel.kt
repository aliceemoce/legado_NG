package io.legado.app.ui.main

import android.app.Application
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.LiveData
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.book.addType
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.isOnLineTxt
import io.legado.app.help.book.isUpError
import io.legado.app.help.book.removeType
import io.legado.app.help.book.publishOnlineChapters
import io.legado.app.help.config.AppConfig
import io.legado.app.help.source.SourceInteractionPolicy
import io.legado.app.model.AutoSourceFinder
import io.legado.app.model.CacheBook
import io.legado.app.model.ReadBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.service.CacheBookService
import io.legado.app.utils.onEachParallel
import io.legado.app.utils.postEvent
import io.legado.app.utils.getPrefLong
import io.legado.app.utils.putPrefLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.collections.forEach
import kotlin.math.min
import io.legado.app.model.RuleUpdate
import io.legado.app.model.SourceCallBack

internal const val HOME_WIDGET_SKIN_REQUEST = "homeWidgetSkinRequest"
internal const val HOME_WIDGET_EDIT_REQUEST = "homeWidgetEditRequest"

class MainViewModel(application: Application) : BaseViewModel(application) {
    private var threadCount = AppConfig.threadCount
    private var poolSize = min(threadCount, AppConst.MAX_THREAD)
    private var upTocPool = Executors.newFixedThreadPool(poolSize).asCoroutineDispatcher()
    private val tocQueueLock = Any()
    private val waitUpTocBooks = ConcurrentLinkedQueue<String>()
    private val urgentUpTocBooks = ConcurrentLinkedQueue<String>()
    private val autoChangeOnFailureBookUrls = ConcurrentHashMap.newKeySet<String>()
    // 入队即占用，涵盖 poll 到并行 action 开始之间的窗口。
    private val reservedUpTocBooks = mutableSetOf<String>()
    private val onUpTocBooks = ConcurrentHashMap.newKeySet<String>()
    private val shelfAutoChangeSemaphore = Semaphore(2)
    private val eventListenerSource = ConcurrentHashMap<BookSource, Boolean>()
    val onUpBooksLiveData = MutableLiveData<Int>()
    private val tocRefreshing = MutableLiveData(false)
    val isTocRefreshing: LiveData<Boolean> = tocRefreshing
    private var upTocJob: Job? = null
    private var cacheBookJob: Job? = null
    private var cleared = false
    private val bookNewsTracker = BookNewsRefreshTracker(
        context.getPrefLong(BookNewsRefreshPolicy.LAST_CHECKED_AT_PREF).takeIf { it > 0L }
    )
    private val mutableBookNewsRefreshState = MutableStateFlow(bookNewsTracker.state)
    internal val bookNewsRefreshState: StateFlow<BookNewsRefreshState> =
        mutableBookNewsRefreshState.asStateFlow()
    private val mutableHomeWidgetSkinRequest = MutableStateFlow<String?>(null)
    internal val homeWidgetSkinRequest = mutableHomeWidgetSkinRequest.asStateFlow()
    private val mutableHomeWidgetEditRequest = MutableStateFlow(false)
    internal val homeWidgetEditRequest = mutableHomeWidgetEditRequest.asStateFlow()

    internal fun requestHomeWidgetEditing(editing: Boolean) {
        mutableHomeWidgetEditRequest.value = editing
    }

    internal fun requestHomeWidgetSkin(id: String?) {
        mutableHomeWidgetSkinRequest.value = id
    }
    var callback: CallBack? = null
    fun setActivityCallback(callback: CallBack) {
        this.callback = callback
    }

    init {
        deleteNotShelfBook()
    }

    override fun onCleared() {
        synchronized(tocQueueLock) {
            cleared = true
            waitUpTocBooks.clear()
            reservedUpTocBooks.clear()
            onUpTocBooks.clear()
            bookNewsTracker.cancel()
            publishBookNewsState()
            tocRefreshing.postValue(false)
            postUpBooksLiveData()
        }
        upTocJob?.cancel()
        cacheBookJob?.cancel()
        super.onCleared()
        upTocPool.close()
    }

    fun upPool() = synchronized(tocQueueLock) {
        if (cleared) return@synchronized
        threadCount = AppConfig.threadCount
        if (upTocJob?.isActive == true || cacheBookJob?.isActive == true) {
            return@synchronized
        }
        val newPoolSize = min(threadCount, AppConst.MAX_THREAD)
        if (poolSize == newPoolSize) {
            return@synchronized
        }
        poolSize = newPoolSize
        upTocPool.close()
        upTocPool = Executors.newFixedThreadPool(poolSize).asCoroutineDispatcher()
    }

    fun isUpdate(bookUrl: String): Boolean {
        return onUpTocBooks.contains(bookUrl)
    }

    fun upAllBookToc() {
        execute {
            addToWaitUp(
                appDb.bookDao.hasUpdateBooks,
                AppConfig.onlyUpdateRead,
                skipBookNewsSuccess = true
            )
        }
    }

    internal fun refreshBookNews(force: Boolean = false) {
        synchronized(tocQueueLock) {
            if (cleared || !bookNewsTracker.tryStart(
                    System.currentTimeMillis(), SystemClock.elapsedRealtime(), force
                )
            ) return
            publishBookNewsState()
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val books = appDb.bookDao.hasUpdateBooks.filter {
                    BookNewsRefreshPolicy.isEligible(it.isLocal, it.isNotShelf, it.canUpdate)
                }
                currentCoroutineContext().ensureActive()
                synchronized(tocQueueLock) {
                    if (cleared) return@synchronized
                    bookNewsTracker.setTargets(
                        books.map { BookNewsCheckTarget(it.bookUrl, it.origin) },
                        System.currentTimeMillis(),
                        reuseSuccessful = !force
                    )
                    publishBookNewsState()
                    enqueueBooks(
                        books.filter { bookNewsTracker.needsCheck(BookNewsCheckTarget(it.bookUrl, it.origin)) },
                        onlyUpdateRead = false, skipBookNewsSuccess = false
                    )
                }
            } catch (e: Throwable) {
                synchronized(tocQueueLock) {
                    bookNewsTracker.cancel()
                    publishBookNewsState()
                }
                if (e is CancellationException) throw e
                AppLog.put("首页书讯检查失败\n${e.localizedMessage}", e)
            }
        }
    }

    /** 调用方持有 tocQueueLock，仅本轮实际检查结束时更新持久化时间。 */
    private fun publishBookNewsState() {
        val previous = mutableBookNewsRefreshState.value
        val next = bookNewsTracker.state
        if (next.lastCheckedAt != previous.lastCheckedAt && next.lastCheckedAt != null) {
            context.putPrefLong(BookNewsRefreshPolicy.LAST_CHECKED_AT_PREF, next.lastCheckedAt)
        }
        mutableBookNewsRefreshState.value = next
    }

    fun ruleSubsUp() {
        execute {
            val ruleSubs = appDb.ruleSubDao.all
            for (ruleSub in ruleSubs) {
                if (ruleSub.autoUpdate) {
                    val checkResult = RuleUpdate.cacheSource(ruleSub)
                    if(checkResult) {
                        callback?.openImportUi(ruleSub.type, ruleSub.url)
                    }
                }
            }
        }
    }

    fun upToc(books: List<Book>, onlyUpdateRead: Boolean) {
        execute(context = upTocPool) {
            val targets = books.filter {
                !it.isLocal && it.canUpdate &&
                    (!onlyUpdateRead || it.getUnreadChapterNum() <= 0)
            }
            addToWaitUp(targets, onlyUpdateRead, urgent = true)
            postTocRefreshing()
        }
    }

    private fun addToWaitUp(
        books: List<Book>,
        onlyUpdateRead: Boolean,
        skipBookNewsSuccess: Boolean = false,
        urgent: Boolean = false
    ) = synchronized(tocQueueLock) {
        enqueueBooks(books, onlyUpdateRead, skipBookNewsSuccess, urgent)
    }

    private fun enqueueBooks(
        books: List<Book>,
        onlyUpdateRead: Boolean,
        skipBookNewsSuccess: Boolean,
        urgent: Boolean = false
    ) {
        if (cleared) return
        books.forEach { book ->
            if (onlyUpdateRead && book.getUnreadChapterNum() > 0) return@forEach
            if (skipBookNewsSuccess && bookNewsTracker.wasSuccessfullyChecked(
                    BookNewsCheckTarget(book.bookUrl, book.origin), System.currentTimeMillis()
                )
            ) return@forEach
            if (urgent) autoChangeOnFailureBookUrls.add(book.bookUrl)
            if (reservedUpTocBooks.add(book.bookUrl)) {
                if (urgent) urgentUpTocBooks.add(book.bookUrl) else waitUpTocBooks.add(book.bookUrl)
            } else if (urgent && waitUpTocBooks.remove(book.bookUrl)) {
                urgentUpTocBooks.add(book.bookUrl)
            }
        }
        if (upTocJob == null && (urgentUpTocBooks.isNotEmpty() || waitUpTocBooks.isNotEmpty())) {
            startUpTocJob()
        }
    }

    private fun startUpTocJob() {
        upPool()
        postTocRefreshing()
        postUpBooksLiveData()
        val job = viewModelScope.launch(upTocPool, start = CoroutineStart.LAZY) {
            flow<String> {
                while (true) {
                    val bookUrl = synchronized(tocQueueLock) {
                        urgentUpTocBooks.poll() ?: waitUpTocBooks.poll()
                    } ?: break
                    emit(bookUrl)
                }
            }.onEachParallel(threadCount) {
                var success: Boolean? = null
                var checkedOrigin: String? = null
                try {
                    onUpTocBooks.add(it)
                    postEvent(EventBus.UP_BOOKSHELF, it)
                    val book = appDb.bookDao.getBook(it)
                    checkedOrigin = book?.origin
                    success = updateToc(it, book)
                    currentCoroutineContext().ensureActive()
                } finally {
                    val operationContext = currentCoroutineContext()
                    val result = success
                    synchronized(tocQueueLock) {
                        onUpTocBooks.remove(it)
                        reservedUpTocBooks.remove(it)
                        autoChangeOnFailureBookUrls.remove(it)
                        if (operationContext.isActive && !cleared && result != null) {
                            bookNewsTracker.complete(it, checkedOrigin, result,
                                System.currentTimeMillis())
                        } else {
                            // A cancelled or interrupted batch must not invent a check time.
                            bookNewsTracker.cancel()
                        }
                        publishBookNewsState()
                        postTocRefreshing()
                    }
                    postEvent(EventBus.UP_BOOKSHELF, it)
                    postUpBooksLiveData()
                }
            }.onCompletion { cause ->
                synchronized(tocQueueLock) {
                    upTocJob = null
                    if (cause != null || cleared) {
                        waitUpTocBooks.clear()
                        urgentUpTocBooks.clear()
                        autoChangeOnFailureBookUrls.clear()
                        reservedUpTocBooks.clear()
                        onUpTocBooks.clear()
                        bookNewsTracker.cancel()
                        publishBookNewsState()
                        tocRefreshing.postValue(false)
                    } else if (urgentUpTocBooks.isNotEmpty() || waitUpTocBooks.isNotEmpty()) {
                        startUpTocJob()
                    } else {
                        tocRefreshing.postValue(false)
                        if (!CacheBookService.isRun) {
                            finishShelfRefresh()
                        }
                    }
                }
                postUpBooksLiveData()
            }.catch {
                AppLog.put("更新目录出错\n${it.localizedMessage}", it)
            }.collect()
        }
        upTocJob = job
        job.start()
    }

    private suspend fun updateToc(bookUrl: String, book: Book?): Boolean {
        book ?: return false
        if (!BookNewsRefreshPolicy.isEligible(book.isLocal, book.isNotShelf, book.canUpdate)) {
            return false
        }
        val oldBook = book.copy()
        val source = appDb.bookSourceDao.getBookSource(book.origin)
        if (source == null) {
            AppLog.put("${book.name} 更新目录失败\n书源不存在")
            if (autoChangeOnFailureBookUrls.contains(bookUrl) &&
                tryAutoChangeOnRefresh(oldBook, book.origin)
            ) return true
            markUpdateError(bookUrl, book.origin)
            return false
        }
        if (source.eventListener) {
            // 使用 putIfAbsent 确保只添加一次
            if (eventListenerSource.putIfAbsent(source, true) == null) {
                // 通知监听事件的书源，书架刷新开始
                SourceCallBack.callBackSource(viewModelScope, SourceCallBack.START_SHELF_REFRESH, source)
            }
        }
        return try {
            val policy = SourceInteractionPolicy(
                blockDialogs = true,
                blockMediaLaunches = true,
                throwOnBlocked = true,
            )
            val toc = withContext(Dispatchers.IO + policy) {
                if (book.tocUrl.isBlank()) {
                    WebBook.getBookInfoAwait(source, book)
                } else {
                    WebBook.runPreUpdateJs(source, book)
                }
                WebBook.getChapterListAwait(source, book).getOrThrow()
            }
            if (toc.isEmpty()) throw NoStackTraceException("目录为空")
            book.removeType(BookType.updateError)
            val changed = publishOnlineChapters(oldBook, book, toc, fromShelf = true)
            if (!changed) ReadBook.onChapterListUpdated(book)
            addDownload(source, book)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            AppLog.put("${book.name} 更新目录失败\n${e.localizedMessage}", e)
            if (autoChangeOnFailureBookUrls.contains(bookUrl) &&
                tryAutoChangeOnRefresh(oldBook, source.bookSourceUrl)
            ) return true
            //这里可能因为时间太长书籍信息已经更改,所以重新获取
            markUpdateError(bookUrl, source.bookSourceUrl)
            false
        }
    }

    private suspend fun tryAutoChangeOnRefresh(book: Book, failedOrigin: String): Boolean {
        if (!AppConfig.autoChangeSource || !book.isOnLineTxt) return false
        return shelfAutoChangeSemaphore.withPermit {
            try {
                AppLog.put("《${book.name}》刷新失败，开始自动换源")
                val policy = SourceInteractionPolicy(
                    blockDialogs = true,
                    blockMediaLaunches = true,
                    throwOnBlocked = true,
                )
                val match = withContext(Dispatchers.IO + policy) {
                    AutoSourceFinder.find(
                        oldBook = book,
                        excludedOrigins = setOf(failedOrigin),
                        timeoutMs = 60_000L,
                    )
                } ?: return@withPermit false
                val newBook = AutoSourceFinder.switchBook(book, match)
                AppLog.put("《${book.name}》刷新自动换源成功：${newBook.originName}（${match.toc.size}章）")
                postEvent(EventBus.SOURCE_CHANGED, newBook.bookUrl)
                postEvent(EventBus.UP_BOOKSHELF, newBook.bookUrl)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.put("《${book.name}》刷新自动换源异常\n${e.localizedMessage}", e)
                false
            }
        }
    }

    private suspend fun markUpdateError(bookUrl: String, origin: String) {
        appDb.withTransaction {
            appDb.bookDao.getBook(bookUrl)?.takeIf {
                it.origin == origin && !it.isLocal && !it.isNotShelf && !it.isUpError
            }?.let {
                it.addType(BookType.updateError)
                appDb.bookDao.update(it)
            }
        }
    }

    private fun postTocRefreshing() {
        tocRefreshing.postValue(
            urgentUpTocBooks.isNotEmpty() || autoChangeOnFailureBookUrls.isNotEmpty()
        )
    }

    fun postUpBooksLiveData(reset: Boolean = false) {
        if (AppConfig.showWaitUpCount) {
            onUpBooksLiveData.postValue(synchronized(tocQueueLock) { reservedUpTocBooks.size })
        } else if (reset) {
            onUpBooksLiveData.postValue(0)
        }
    }

    @Synchronized
    private fun addDownload(source: BookSource, book: Book) {
        if (AppConfig.preDownloadNum == 0) return
        val endIndex = min(
            book.totalChapterNum - 1,
            book.durChapterIndex.plus(AppConfig.preDownloadNum)
        )
        val cacheBook = CacheBook.getOrCreate(source, book)
        cacheBook.addDownload(book.durChapterIndex, endIndex)
    }

    private fun finishShelfRefresh() {
        //开始缓存前，通知监听事件的书源，书架刷新已完成
        eventListenerSource.toList().forEach {
            SourceCallBack.callBackSource(viewModelScope, SourceCallBack.END_SHELF_REFRESH, it.first)
        }
        eventListenerSource.clear()
        startShelfCacheIfNeeded()
    }

    /** 在 tocQueueLock 内交接任务，手动缓存运行时继续由服务处理共用队列。 */
    private fun startShelfCacheIfNeeded() {
        if (cleared || upTocJob != null || cacheBookJob != null || CacheBookService.isRun ||
            AppConfig.preDownloadNum == 0 || !CacheBook.isRun
        ) return
        val pool = upTocPool
        val job = viewModelScope.launch(pool, start = CoroutineStart.LAZY) {
            val monitor = launch {
                while (isActive && CacheBook.isRun) {
                    val isOnUpTocBooksEmpty = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        onUpTocBooks.isEmpty()
                    } else {
                        var isEmpty = true
                        onUpTocBooks.forEach { _ ->
                            isEmpty = false
                            return@forEach
                        }
                        isEmpty
                    }
                    //有目录更新是不缓存,优先更新目录,现在更多网站限制并发
                    CacheBook.setWorkingState(waitUpTocBooks.isEmpty() && isOnUpTocBooksEmpty)
                    delay(1000)
                }
            }
            try {
                CacheBook.startProcessJob(pool)
            } finally {
                // 队列已排空时结束监控，避免下一批入队让监控独自保持存活。
                monitor.cancel()
            }
        }
        cacheBookJob = job
        job.invokeOnCompletion { cause ->
            synchronized(tocQueueLock) {
                if (cacheBookJob !== job) return@synchronized
                cacheBookJob = null
                // 从上次判空到任务真正退出之间，另一次书架刷新可能已经完成。
                if (cause == null) startShelfCacheIfNeeded()
            }
        }
        job.start()
    }

    fun restoreWebDav(name: String) {
        execute {
            AppWebDav.restoreWebDav(name)
        }
    }

    private fun deleteNotShelfBook() {
        execute {
            appDb.bookDao.deleteNotShelfBook()
        }
    }

    interface CallBack {
        fun openImportUi(type: Int, source: String)
    }

}
