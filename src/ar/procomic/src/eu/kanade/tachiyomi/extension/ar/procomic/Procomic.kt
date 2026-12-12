package eu.kanade.tachiyomi.extension.ar.procomic

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.lib.cronet.cronet
import keiyoushi.lib.imagedecoder.ImageDecoder
import keiyoushi.network.Fetch
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.NativeWebViewApi
import keiyoushi.utils.WebMessageReplyProxy
import keiyoushi.utils.WebViewScope
import keiyoushi.utils.WebViewTimeoutException
import keiyoushi.utils.firstInstance
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.getTurnstileToken
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.string
import keiyoushi.utils.toJsonString
import keiyoushi.utils.ui.topActivity
import keiyoushi.utils.ui.usable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Source
abstract class Procomic :
    KeiSource(),
    ConfigurableSource {
    private val preferences by getPreferencesLazy {
        // The device keys of the app-API versions.
        edit().remove("device_id").remove("device_key").remove("device_public_key").remove("attest_at").apply()
    }

    private val siteHost get() = baseUrl.toHttpUrl().host
    private val mirrorHost = MIRROR_URL.toHttpUrl().host
    private val hosts get() = listOf(siteHost, mirrorHost)

    // The host whose reader last asked for a chapter's media: the site reads on one host, sends the other's chapters
    // to the series page, and has swapped the two before.
    @Volatile private var learnedReaderHost: String? = null
    private val readerHost get() = learnedReaderHost ?: siteHost

    override fun OkHttpClient.Builder.configureClient() = this
        // The listing API 403s requests closer than about 5 s apart.
        .rateLimit(1, 5.seconds) { it.encodedPath == "/api/public/content" }
        .rateLimit(3) { it.host in hosts }
        .addCookie({ siteHost }, ::safeBrowsingCookies)
        .addCookie({ mirrorHost }, ::safeBrowsingCookies)
        .addInterceptor(::retryStalls)
        .addInterceptor(::pageInterceptor)
        .addInterceptor(::keepSharedImage)
        .cronet()

    // Apply safe-browsing per request while preserving all other cookies supplied by the reader.
    private fun safeBrowsingCookies() = listOf(
        SAFE_BROWSING_COOKIE to if (preferences.getBoolean(SHOW_SENSITIVE_KEY, false)) "off" else "on",
    )

    // The reader serves page images from the root CDN domain and its subdomains.
    private fun isImageHost(host: String?): Boolean = host == IMAGE_ROOT_DOMAIN || host?.endsWith(IMAGE_DOMAIN) == true

    @Volatile private var listToken: String? = null
    private val listTokenMutex = Mutex()

    private var popularPage = 1
    private var latestPage = 1
    private var searchPage = 1

    override suspend fun getPopularManga(page: Int): MangasPage = listing(page, ::popularPage) {
        addQueryParameter("sort", "popular")
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = listing(page, ::latestPage) {
        addQueryParameter("sort", "latest_chapter")
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val genres = filters.firstInstanceOrNull<GenreFilter>()
        val included = genres?.included.orEmpty()
        val excluded = genres?.excluded.orEmpty()
        // Genres are matched here, so take the API's largest pages.
        val limit = if (included.isEmpty() && excluded.isEmpty()) LIST_LIMIT else GENRE_LIST_LIMIT
        return listing(page, ::searchPage, limit, { it.hasGenres(included, excluded) }) {
            searchQuery(query, filters)
        }
    }

    private fun HttpUrl.Builder.searchQuery(query: String, filters: FilterList) {
        if (query.isNotBlank()) addQueryParameter("search", query)
        addQueryParameter("sort", filters.firstInstance<SortFilter>().selected)
        filters.firstInstance<TypeFilter>().selected?.let { addQueryParameter("type", it) }
        filters.firstInstance<StatusFilter>().selected?.let { addQueryParameter("progress", it) }
        filters.firstInstance<YearFilter>().selected?.let { addQueryParameter("year", it) }
    }

    // Skips API pages with nothing readable (most of Latest is novels), so the app's page number and the API's
    // drift apart.
    private suspend fun listing(
        page: Int,
        cursor: KMutableProperty0<Int>,
        limit: Int = LIST_LIMIT,
        keep: (ContentDto) -> Boolean = { true },
        query: HttpUrl.Builder.() -> Unit,
    ): MangasPage {
        if (page == 1) cursor.set(1)
        while (true) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegments("api/public/content")
                .apply(query)
                .addQueryParameter("limit", limit.toString())
                .addQueryParameter("page", cursor.get().toString())
                .build()
            val data = listingPage(url).parseAs<ContentPageDto>()
            cursor.set(cursor.get() + 1)
            val showSensitiveContent = preferences.getBoolean(SHOW_SENSITIVE_KEY, false)
            val mangas = data.data
                .filter { it.isReadable(showSensitiveContent) && keep(it) }
                .map { it.toDetails(siteHost) }
            if (mangas.isNotEmpty() || !data.hasNextPage) return MangasPage(mangas, data.hasNextPage)
        }
    }

    // Later pages and filters want a Turnstile token from the site's series page; tokens last about 5 min.
    private suspend fun listingPage(url: HttpUrl): Response {
        val token = listToken
        return try {
            client.get(url, listHeaders(token), Fetch.XHR.from(seriesUrl))
        } catch (e: HttpException) {
            if (e.code != 403) throw e
            client.get(url, listHeaders(newListToken(token)), Fetch.XHR.from(seriesUrl))
        }
    }

    // Reuses a token another request minted meanwhile.
    private suspend fun newListToken(stale: String?): String = listTokenMutex.withLock {
        listToken?.takeIf { it != stale }
            ?: getTurnstileToken(seriesUrl, TURNSTILE_SITE_KEY).also { listToken = it }
    }

    private val seriesUrl get() = "$baseUrl/$lang/series"

    private fun listHeaders(token: String?) = token?.let { headersBuilder().set("x-turnstile-token", it).build() } ?: headers

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host !in hosts) return null
        val segments = url.pathSegments.filterNot { it in LOCALES }
        val id = segments.lastOrNull()?.substringAfterLast('-')?.toIntOrNull() ?: return null
        val seriesId = if (segments.first() == "chapter") {
            apiOrNull("chapters", id)?.parseAs<ChapterRefDto>()?.contentId ?: return null
        } else {
            id
        }
        val series = apiOrNull("content", seriesId)?.parseAs<ContentDto>() ?: return null
        val showSensitiveContent = preferences.getBoolean(SHOW_SENSITIVE_KEY, false)
        return series.takeIf { it.isReadable(showSensitiveContent) }?.toDetails(siteHost)
    }

    private suspend fun apiOrNull(path: String, id: Int): Response? {
        val response = client.get(apiUrl(path, id), Fetch.XHR, ensureSuccess = false)
        if (response.isSuccessful) return response
        response.close()
        if (response.code == 404) return null
        throw HttpException(response.code)
    }

    private fun apiUrl(path: String, id: Int) = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments("api/public")
        .addPathSegment(path)
        .addPathSegment(id.toString())
        .build()

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        // Entries added by the app-API versions have no type, which the chapter list needs.
        val details = if (fetchDetails || "type" !in manga.memo) {
            async { client.get(apiUrl("content", manga.url.toInt()), Fetch.XHR).parseAs<ContentDto>().toDetails(siteHost) }
        } else {
            null
        }
        val chapterList = if (fetchChapters) {
            async { getChapterList(if ("type" in manga.memo) manga else details!!.await()) }
        } else {
            null
        }
        SMangaUpdate(details?.await() ?: manga, chapterList?.await() ?: chapters)
    }

    private suspend fun getChapterList(manga: SManga): List<SChapter> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/public")
            .addPathSegment(manga.memo["type"]!!.string)
            .addPathSegment(manga.url)
            .addPathSegment("chapters")
            .addQueryParameter("limit", CHAPTER_LIMIT.toString())
            .addQueryParameter("order", "desc")
            .build()

        val first = client.get(url.newBuilder().addQueryParameter("page", "1").build(), Fetch.XHR)
            .parseAs<ChapterPageDto>()
        val pages = (first.total + CHAPTER_LIMIT - 1) / CHAPTER_LIMIT
        val rest = coroutineScope {
            (2..pages).map { page ->
                async {
                    client.get(url.newBuilder().addQueryParameter("page", page.toString()).build(), Fetch.XHR)
                        .parseAs<ChapterPageDto>()
                }
            }.awaitAll()
        }

        val slug = manga.memo["slug"]!!.string
        val showLocked = preferences.getBoolean(SHOW_LOCKED_KEY, false)
        return (listOf(first) + rest).asSequence()
            .flatMap { it.data.asSequence() }
            .filter { it.isArabic }
            .filter { showLocked || !it.isLocked }
            .map { it.toSChapter(slug) }
            .toList()
    }

    override fun getMangaUrl(manga: SManga): String = baseUrl.toHttpUrl().newBuilder()
        .host(readerHost)
        .addPathSegment(lang)
        .addPathSegment("${manga.memo["slug"]!!.string}-${manga.url}")
        .build()
        .toString()

    override fun getChapterUrl(chapter: SChapter): String = baseUrl.toHttpUrl().newBuilder()
        .host(readerHost)
        .addPathSegment(lang)
        .addPathSegment("chapter")
        .addPathSegment("${chapter.memo["slug"]!!.string}-${chapter.memo["number"]!!.string}-${chapter.url}")
        .build()
        .toString()

    // The site's reader hands out pages only to a browser running it, so each chapter is opened in the reader in a
    // WebView and read like a person would: every page scrolls the reader to it, and the images the reader loads
    // are shared with the app.
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        return List(session(chapterUrl).pageCount()) { index ->
            val url = HttpUrl.Builder()
                .scheme("http")
                .host(PAGE_HOST)
                .fragment(PageRefDto(chapterUrl, index).toJsonString())
                .build()
            Page(index, imageUrl = url.toString())
        }
    }

    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val sessions = object : LruCache<String, ReaderSession>(MAX_SESSIONS) {
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: ReaderSession, newValue: ReaderSession?) {
            oldValue.close()
        }
    }

    @Synchronized
    private fun session(chapterUrl: String): ReaderSession = sessions[chapterUrl]?.takeUnless { it.closed }
        ?: ReaderSession(chapterUrl).also { sessions.put(chapterUrl, it) }

    // A chapter open in the site's reader, closed after a while without page requests.
    private inner class ReaderSession(private val chapterUrl: String) {
        private val started = CompletableDeferred<Unit>()

        // The main frame's script world, from its latest ready message: the reader looks for scripts of ours on its page.
        @Volatile
        private var reader: WebMessageReplyProxy? = null
        private val images = ConcurrentHashMap<String, CompletableDeferred<ByteArray>>()

        // Serialize only DOM/viewport capture within this WebView. Image-byte downloads run outside this lock.
        private val pageCaptureMutex = Mutex()
        private var lastSlotCapture: TimeMark? = null
        private var reloads = 0
        private var reloaded: Double? = null

        @Volatile
        private var lastUsed = TimeSource.Monotonic.markNow()

        @Volatile
        var closed = false
            private set

        @Volatile
        private var failure: Throwable? = null

        private val triedHosts = mutableListOf<String>()

        private lateinit var scope: WebViewScope<Unit>

        @Volatile
        private var checkSince: TimeMark? = null

        // Main thread only.
        private var check: Dialog? = null
        private var unhookCheck: (() -> Unit)? = null

        private val job = sessionScope.launch {
            try {
                runWebView<Unit>(SESSION_TIMEOUT) { open() }
            } catch (e: Throwable) {
                failure = e.takeUnless { it is CancellationException || it is WebViewTimeoutException }
                started.completeExceptionally(e)
            } finally {
                closed = true
                Handler(Looper.getMainLooper()).post { dismissCheck() }
            }
        }

        fun close() {
            closed = true
            job.cancel()
        }

        private fun WebViewScope<Unit>.open() {
            scope = this
            val origins = hosts.map { "https://$it" }.toSet()
            webMessageBridge(BRIDGE, origins, WORLD) { message, proxy ->
                if (message == READY && proxy.isMainFrame == true) reader = proxy
            }
            addJavaScriptOnEvent("$BRIDGE.postMessage('$READY')", worldName = WORLD, allowedOriginRules = origins)
            interceptRequest { request ->
                val url = request.url
                if (url.host in hosts && url.path.orEmpty().startsWith(DEFERRED_MEDIA_PATH)) {
                    learnedReaderHost = url.host
                    checkSince = null
                    closeCheck()
                }
                share(request)
            }
            poll(IDLE_TIMEOUT / 4) {
                if (lastUsed.elapsedNow() > IDLE_TIMEOUT) resolve(Unit)
            }
            onPageFinished { landed(it) }
            loadUrl(tryHost(readerHost))
            started.complete(Unit)
        }

        private fun tryHost(host: String): String {
            triedHosts += host
            return chapterUrl.toHttpUrl().newBuilder().host(host).build().toString()
        }

        // The other host, for a chapter the site sent off the chapter route.
        private fun WebViewScope<Unit>.landed(url: String) {
            val page = url.toHttpUrlOrNull()?.takeIf { it.host in hosts } ?: return
            if ("chapter" in page.pathSegments) return
            // A late event from a host already left.
            if (page.host in triedHosts && page.host != triedHosts.last()) return
            val next = hosts.firstOrNull { it !in triedHosts }
                ?: return reject(IOException("The site did not open the chapter, open it in WebView"))
            evaluateJs("location.replace(${tryHost(next).toJsonString()})")
        }

        // The check passes by itself on most connections; others get a checkbox, which only a visible page can take.
        private fun awaitCheck() {
            val since = checkSince ?: TimeSource.Monotonic.markNow().also { checkSince = it }
            if (since.elapsedNow() >= CHECK_GRACE) scope.showCheck()
        }

        @OptIn(NativeWebViewApi::class)
        private fun WebViewScope<Unit>.showCheck() = withNativeWebView { view ->
            if (check != null) return@withNativeWebView
            val activity = runCatching { topActivity() }.getOrNull()?.takeIf { it.usable() }
                ?: return@withNativeWebView reject(IOException("Open the chapter in the reader to pass the site's security check"))
            val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar).apply {
                window?.apply {
                    setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setDimAmount(0.6f)
                }
                setContentView(view)
                setOnDismissListener {
                    hideCheck(view)
                    reject(IOException("Complete the site's security check to read this chapter"))
                }
            }
            // A new screen (rotation, another chapter) shows it again on the next poll.
            val callbacks = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityDestroyed(destroyed: Activity) {
                    if (destroyed === activity) hideCheck(view)
                }
                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
                override fun onActivityStarted(activity: Activity) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            }
            activity.application.registerActivityLifecycleCallbacks(callbacks)
            unhookCheck = { activity.application.unregisterActivityLifecycleCallbacks(callbacks) }
            check = dialog
            dialog.show()
        }

        @OptIn(NativeWebViewApi::class)
        private fun closeCheck() = scope.withNativeWebView { view -> if (check != null) hideCheck(view) }

        private fun hideCheck(view: View) {
            dismissCheck()
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            layOutHidden(view)
        }

        private fun dismissCheck() {
            unhookCheck?.invoke()
            unhookCheck = null
            val dialog = check ?: return
            check = null
            dialog.setOnDismissListener(null)
            runCatching { if (dialog.isShowing) dialog.dismiss() }
        }

        // Sends the reader's page images through the source's client, which keeps a copy for the app.
        private fun WebViewScope<Unit>.share(request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            if (request.method != "GET" || "Origin" in request.requestHeaders || !isImageHost(url.host) || IMAGE_PATHS.none(url.path.orEmpty()::startsWith)) return null
            // A failed load (a cancelled deferred) starts over.
            val image = images.compute(url.toString()) { _, old -> old?.takeUnless { it.isCancelled } ?: CompletableDeferred() }!!
            return proxyRequest(request, client) { tag(SharedImage::class.java, SharedImage(image)) }
        }

        suspend fun pageCount(): Int = waitFor(null) {
            pageCaptureMutex.withLock { slot(0).count }
        }

        suspend fun page(index: Int, call: Call): Buffer = withCallCancellation(call) {
            // Mihon holds a source page slot until this call returns. Bound the full operation so a
            // stalled WebView/CDN request cannot retain that slot indefinitely.
            val result = withTimeoutOrNull(PAGE_OPERATION_TIMEOUT) {
                // The reader has one viewport. Lock one DOM capture at a time, not the entire wait:
                // otherwise one page that never appears blocks every other page behind the mutex.
                val slot = waitFor(call, PAGE_CAPTURE_TIMEOUT) {
                    pageCaptureMutex.withLock {
                        slot(index).takeIf { it.url != null || it.pieces != null }
                    }
                }
                val origin = slot.origin ?: throw IOException("Missing reader origin, open the chapter again")
                if (origin.toHttpUrlOrNull()?.host !in hosts) {
                    throw IOException("Unexpected page origin, open the chapter in WebView")
                }
                val urls = listOfNotNull(slot.url) + slot.pieces.orEmpty().map { it.url }
                if (urls.isEmpty() || urls.any { !isImageHost(it.toHttpUrlOrNull()?.host) }) {
                    throw IOException("Unexpected page image URL, open the chapter in WebView")
                }

                // Give the WebView request interceptor a brief chance to register shared image promises.
                // This avoids racing a second direct CDN request against the browser's own image request.
                val sharedImages = awaitSharedImages(urls, call)
                try {
                    slot.url?.let { Buffer().write(image(it, origin, call, sharedImages[it])) }
                        ?: stitch(slot.pieces ?: throw IOException("The reader returned an empty page")) {
                            image(it, origin, call, sharedImages[it])
                        }
                } finally {
                    sharedImages.forEach { (url, shared) -> images.remove(url, shared) }
                }
            } ?: throw IOException("Timed out while loading a ProComic page; retry the chapter")
            result
        }

        private suspend fun awaitSharedImages(
            urls: List<String>,
            call: Call,
        ): Map<String, CompletableDeferred<ByteArray>> {
            val startedAt = TimeSource.Monotonic.markNow()
            while (!call.isCanceled() && urls.any { images[it] == null } && startedAt.elapsedNow() < SHARED_IMAGE_GRACE) {
                delay(SHARED_IMAGE_POLL)
            }
            // Remove only the exact promises this page observed. A newer WebView retry for the same
            // URL must not be removed by an older page request finishing later.
            return urls.mapNotNull { url -> images[url]?.let { url to it } }.toMap()
        }

        private suspend fun slot(index: Int): SlotDto {
            lastUsed = TimeSource.Monotonic.markNow()
            if (closed) throw failure?.let { it as? IOException ?: IOException(it) } ?: IOException("The reader was closed, open the chapter again")
            started.await()

            // pageCaptureMutex keeps this lazy WebView viewport on the requested page until its
            // CDN URLs are discoverable. page() releases that mutex before downloading image bytes.
            val currentReader = reader ?: return SlotDto()
            val previous = lastSlotCapture
            if (previous != null) {
                val elapsed = previous.elapsedNow()
                if (elapsed < SLOT_CAPTURE_INTERVAL) delay(SLOT_CAPTURE_INTERVAL - elapsed)
            }
            val script = "(${javaClass.getResource("/assets/slot.js")!!.readText()})($index)"
            val result = withTimeoutOrNull(SCRIPT_TIMEOUT) {
                suspendCancellableCoroutine { continuation -> currentReader.evaluateJs(script) { continuation.resume(it) } }
            }
            lastSlotCapture = TimeSource.Monotonic.markNow()
            val slot = result?.parseAs<SlotDto?>() ?: return SlotDto()
            if (slot.blocked) {
                throw IOException("ProComic is blocking guest browser reading. Use the site's supported reading method to continue.")
            }
            if (slot.check) {
                awaitCheck()
                return SlotDto()
            }
            val failed = slot.error ?: return slot
            synchronized(this) {
                // Every poller sees the same failed page until the reload lands.
                if (failed == reloaded) return SlotDto()
                reloaded = failed
                if (reloads++ >= MAX_RELOADS) {
                    close()
                    throw IOException("The site is not responding, try again later")
                }
            }
            currentReader.evaluateJs("location.reload()")
            return SlotDto()
        }

        private suspend fun <T : Any> waitFor(
            call: Call?,
            timeout: Duration = PAGE_TIMEOUT,
            block: suspend () -> T?,
        ): T = withTimeoutOrNull(timeout) {
            var result: T? = null
            while (result == null) {
                // Check before touching WebView so an already-canceled queue item does no more work.
                if (call?.isCanceled() == true) throw IOException("Canceled")
                result = block()
                if (result == null) delay(POLL_INTERVAL)
            }
            result
        } ?: throw IOException("No pages found, open the chapter in WebView")

        // Watch the original Mihon call from before it waits for the viewport mutex. An OkHttp
        // interceptor's runBlocking coroutine is not cancelled automatically when its outer Call is
        // cancelled, so this must cover lock acquisition, DOM polling, shared-image waiting and bytes.
        private suspend fun <T> withCallCancellation(call: Call, block: suspend () -> T): T = coroutineScope {
            if (call.isCanceled()) throw IOException("Canceled")
            val watcher = launch {
                while (!call.isCanceled()) delay(CALL_CANCELLATION_POLL)
                throw IOException("Canceled")
            }
            try {
                block()
            } finally {
                watcher.cancel()
            }
        }

        // The copy of an image the reader loaded, or the image itself when the reader's load failed or came from its
        // own cache.
        private suspend fun image(
            url: String,
            origin: String,
            call: Call,
            shared: CompletableDeferred<ByteArray>?,
        ): ByteArray {
            lastUsed = TimeSource.Monotonic.markNow()
            if (call.isCanceled()) throw IOException("Canceled")
            if (shared != null) {
                try {
                    val sharedBytes = withTimeoutOrNull(IMAGE_TIMEOUT) { shared.await() }
                    if (sharedBytes?.isSupportedImagePayload() == true) return sharedBytes
                } catch (e: CancellationException) {
                    if (call.isCanceled()) throw IOException("Canceled", e)
                    // A cancelled WebView image is not a cancelled Mihon request; fall back to the CDN.
                } finally {
                    images.remove(url, shared)
                }
            }

            var attempt = 0
            while (true) {
                lastUsed = TimeSource.Monotonic.markNow()
                if (call.isCanceled()) throw IOException("Canceled")
                try {
                    return client.get(url, Fetch.IMAGE.from("$origin/"), ensureSuccess = false).use { response ->
                        if (!response.isSuccessful) {
                            throw ImageHttpException(response.code, retryAfterMillis(response.header("Retry-After")))
                        }
                        val contentType = response.body.contentType()?.toString()
                        response.body.bytes().also {
                            if (!it.isSupportedImagePayload(contentType)) {
                                throw InvalidImagePayloadException()
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (call.isCanceled()) throw IOException("Canceled", e)
                    if (e is CancellationException) throw e
                    val retryable = when (e) {
                        is ImageHttpException -> e.code in RETRYABLE_IMAGE_CODES
                        is InvalidImagePayloadException -> false
                        is IOException -> true
                        else -> false
                    }
                    if (!retryable || attempt >= IMAGE_RETRY_ATTEMPTS) {
                        if (e is ImageHttpException && e.code in setOf(401, 403)) {
                            throw IOException(
                                "The site or CDN rejected the image request (HTTP ${e.code}). " +
                                    "Complete any security check in the site's reader, then retry the chapter.",
                                e,
                            )
                        }
                        throw e
                    }
                    attempt++
                    val serverDelay = (e as? ImageHttpException)?.retryAfterMillis
                    val backoff = when {
                        serverDelay != null -> {
                            if (serverDelay > MAX_RETRY_AFTER_DELAY) {
                                throw IOException("The server requested a longer retry delay; try the chapter again later.", e)
                            }
                            serverDelay
                        }
                        e is ImageHttpException && e.code == 429 -> RATE_LIMIT_RETRY_DELAY
                        else -> minOf(IMAGE_RETRY_MAX_DELAY, IMAGE_RETRY_DELAY * (1L shl (attempt - 1)))
                    }
                    delay(backoff)
                }
            }
        }
    }

    // The site often stops sending an API response just before its end. Read API bodies in full here, so a
    // stalled one times out quickly and is asked for again.
    private fun retryStalls(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host !in hosts || !request.url.encodedPath.startsWith("/api/")) return chain.proceed(request)
        val call = chain.call()
        val stallChain = chain.withReadTimeout(STALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        var attempts = 0
        while (true) {
            if (call.isCanceled()) throw IOException("Canceled")
            attempts++
            try {
                val response = stallChain.proceed(request)
                val body = response.body.use { it.bytes().toResponseBody(it.contentType()) }
                return response.newBuilder().body(body).build()
            } catch (e: IOException) {
                // Do not restart an API request Mihon has already cancelled.
                if (call.isCanceled() || attempts >= STALL_ATTEMPTS) throw e
                val backoff = minOf(STALL_RETRY_MAX_DELAY, STALL_RETRY_DELAY * (1L shl (attempts - 1)))
                try {
                    TimeUnit.MILLISECONDS.sleep(backoff)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while retrying a stalled ProComic API request", interrupted)
                }
            }
        }
    }

    private fun keepSharedImage(chain: Interceptor.Chain): Response {
        val image = chain.request().tag(SharedImage::class.java)?.image ?: return chain.proceed(chain.request())
        try {
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) {
                image.cancel(
                    CancellationException("Shared image request failed with HTTP ${response.code}").apply {
                        initCause(HttpException(response.code))
                    },
                )
                return response
            }
            val contentType = response.body.contentType()?.toString()
            val bytes = response.peekBody(Long.MAX_VALUE).bytes()
            if (bytes.isSupportedImagePayload(contentType)) {
                image.complete(bytes)
            } else {
                image.cancel(CancellationException("The CDN returned a non-image response"))
            }
            return response
        } catch (e: IOException) {
            image.cancel(CancellationException("Shared image request failed").apply { initCause(e) })
            throw e
        }
    }

    private fun pageInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != PAGE_HOST) return chain.proceed(request)
        val ref = request.url.fragment!!.parseAs<PageRefDto>()
        val buffer = try {
            runBlocking { session(ref.chapter).page(ref.index, chain.call()) }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // An interceptor may only throw IOException.
            throw IOException(e)
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(buffer.asResponseBody(null, buffer.size))
            .build()
    }

    private suspend fun stitch(pieces: List<PieceDto>, image: suspend (String) -> ByteArray): Buffer {
        var bitmap: Bitmap? = null
        try {
            if (pieces.isEmpty()) throw IOException("The reader returned an empty composite page")
            lateinit var canvas: Canvas
            pieces.indices.chunked(4).forEach { batch ->
                val data = coroutineScope { batch.map { index -> async { image(pieces[index].url) } }.awaitAll() }
                batch.forEachIndexed { batchIndex, index ->
                    val piece = pieces[index]
                    val decoded = ImageDecoder.decode(data[batchIndex])
                    try {
                        if (bitmap == null) {
                            // The page's size, from the first piece's size and its share of the page.
                            val width = (decoded.width / piece.width).roundToInt()
                            val height = (decoded.height / piece.height).roundToInt()
                            if (width <= 0 || height <= 0) throw IOException("The reader returned invalid page dimensions")
                            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            canvas = Canvas(bitmap)
                        }
                        val destination = Rect(
                            kotlin.math.floor((piece.left * canvas.width).toDouble()).toInt().coerceIn(0, canvas.width),
                            kotlin.math.floor((piece.top * canvas.height).toDouble()).toInt().coerceIn(0, canvas.height),
                            kotlin.math.ceil(((piece.left + piece.width) * canvas.width).toDouble()).toInt().coerceIn(0, canvas.width),
                            kotlin.math.ceil(((piece.top + piece.height) * canvas.height).toDouble()).toInt().coerceIn(0, canvas.height),
                        )
                        if (destination.width() <= 0 || destination.height() <= 0) {
                            throw IOException("The reader returned an invalid image slice")
                        }
                        canvas.drawBitmap(decoded, null, destination, null)
                    } finally {
                        decoded.recycle()
                    }
                }
            }
            return Buffer().apply { bitmap!!.compress(Bitmap.CompressFormat.JPEG, 90, outputStream()) }
        } finally {
            bitmap?.recycle()
        }
    }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/api/categories/series/genres", Fetch.XHR)
        .parseAs<JsonElement>()

    override fun getFilterList(data: JsonElement?): FilterList {
        val genres = data?.parseAs<List<GenreDto>>().orEmpty()
        return FilterList(
            buildList {
                add(TypeFilter())
                add(StatusFilter())
                add(YearFilter())
                add(SortFilter())
                if (genres.isNotEmpty()) add(GenreFilter(genres))
            },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_LOCKED_KEY
            title = "إظهار الفصول المقفلة"
            summary = "الفصول التي تحتاج عملات أو رابط مختصر أو اشتراك لفتحها على الموقع"
            setDefaultValue(false)
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = SHOW_SENSITIVE_KEY
            title = "التصفح دون حماية"
            summary = "إيقاف Cookie التصفح الآمن لموقع ProComic؛ لا يمنح صلاحية الوصول إلى الأعمال أو الفصول المقفلة"
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val LIST_LIMIT = 12
        private const val GENRE_LIST_LIMIT = 50
        private const val CHAPTER_LIMIT = 100
        private const val MIRROR_URL = "https://procomic.net"
        private const val DEFERRED_MEDIA_PATH = "/chapter-deferred-media/"
        private val LOCALES = setOf("ar", "en")
        private const val IMAGE_ROOT_DOMAIN = "procomic.im"
        private const val IMAGE_DOMAIN = ".procomic.im"

        // Paths of the reader's page images, older chapters use /api/cdn-image.
        private val IMAGE_PATHS = listOf("/i/", "/chapters/", "/api/cdn-image")

        // Kept from the versions that stitched pieces here, so page lists cached by the app still load.
        private const val PAGE_HOST = "procomic.pieces"
        private const val BRIDGE = "procomicReader"
        private const val WORLD = "procomic"
        private const val READY = "ready"
        private const val TURNSTILE_SITE_KEY = "0x4AAAAAACk1d7qWJi_of2qU"
        private val POLL_INTERVAL = 250.milliseconds
        private const val MAX_RELOADS = 2
        private const val MAX_SESSIONS = 2
        private val SESSION_TIMEOUT = 2.hours
        private val IDLE_TIMEOUT = 5.minutes
        private val PAGE_TIMEOUT = 2.minutes
        private val PAGE_CAPTURE_TIMEOUT = 45.seconds
        private val PAGE_OPERATION_TIMEOUT = 90.seconds
        private val IMAGE_TIMEOUT = 5.seconds

        // Allow the WebView resource interceptor to register the image before using a direct CDN fallback.
        private val SHARED_IMAGE_GRACE = 200.milliseconds
        private val SHARED_IMAGE_POLL = 25.milliseconds

        // The reader's viewport is lazy and singular. Pace only scroll/DOM captures, not image downloads.
        private val SLOT_CAPTURE_INTERVAL = 350.milliseconds
        private val CALL_CANCELLATION_POLL = 100.milliseconds
        private const val IMAGE_RETRY_ATTEMPTS = 5
        private const val IMAGE_RETRY_DELAY = 500L
        private const val IMAGE_RETRY_MAX_DELAY = 8000L
        private val RETRYABLE_IMAGE_CODES = setOf(408, 425, 429, 500, 502, 503, 504)
        private val SCRIPT_TIMEOUT = 10.seconds

        // How long the security check may take to pass on its own.
        private val CHECK_GRACE = 15.seconds

        private const val STALL_TIMEOUT_SECONDS = 5
        private const val STALL_ATTEMPTS = 4
        private const val STALL_RETRY_DELAY = 300L
        private const val STALL_RETRY_MAX_DELAY = 1200L
        private const val RATE_LIMIT_RETRY_DELAY = 5000L
        private const val MAX_RETRY_AFTER_DELAY = 60000L
        private const val SHOW_LOCKED_KEY = "showLockedChapters"
        private const val SHOW_SENSITIVE_KEY = "showSensitiveContent"
        private const val SAFE_BROWSING_COOKIE = "safe_browsing"
    }
}

// The size core gives the reader's WebView off-window, restored after the check dialog.
private fun layOutHidden(view: View) {
    val metrics = Resources.getSystem().displayMetrics
    view.layoutParams = ViewGroup.LayoutParams(metrics.widthPixels, metrics.heightPixels)
    view.measure(
        View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
    )
    view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
}

private class ImageHttpException(
    val code: Int,
    val retryAfterMillis: Long?,
) : IOException("The CDN returned HTTP $code")

private class InvalidImagePayloadException : IOException("The CDN returned a non-image response")

private fun retryAfterMillis(value: String?): Long? {
    val header = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
    header.toLongOrNull()?.let { return (it * 1000L).coerceAtLeast(0L) }
    return runCatching {
        val formatter = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }
        (formatter.parse(header)?.time?.minus(System.currentTimeMillis()))?.coerceAtLeast(0L)
    }.getOrNull()
}

// A page image the reader loads, kept for the app.
private class SharedImage(val image: CompletableDeferred<ByteArray>)

// Avoid treating successful HTML/JSON challenge responses as readable chapter images.
private fun ByteArray.isSupportedImagePayload(contentType: String? = null): Boolean {
    if (size < 12) return false
    fun unsigned(index: Int) = this[index].toInt() and 0xFF
    fun ascii(offset: Int, length: Int) = String(this, offset, length, Charsets.US_ASCII)

    val jpeg = unsigned(0) == 0xFF && unsigned(1) == 0xD8 && unsigned(2) == 0xFF
    val png = unsigned(0) == 0x89 && ascii(1, 3) == "PNG" &&
        unsigned(4) == 0x0D && unsigned(5) == 0x0A && unsigned(6) == 0x1A && unsigned(7) == 0x0A
    val gif = ascii(0, 6) in setOf("GIF87a", "GIF89a")
    val webp = ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP"
    val isoBmffBrand = if (ascii(4, 4) == "ftyp") ascii(8, 4) else ""
    val avifOrHeif = isoBmffBrand in setOf(
        "avif", "avis", "heic", "heix", "hevc", "hevx", "heis", "hevm", "mif1", "msf1",
    )
    val jpegXl = (unsigned(0) == 0xFF && unsigned(1) == 0x0A) ||
        (
            ascii(0, 4) == "\u0000\u0000\u0000\u000C" && ascii(4, 4) == "JXL " &&
                unsigned(8) == 0x0D && unsigned(9) == 0x0A && unsigned(10) == 0x87 && unsigned(11) == 0x0A
            )
    val tiff = (ascii(0, 2) == "II" && unsigned(2) == 0x2A && unsigned(3) == 0x00) ||
        (ascii(0, 2) == "MM" && unsigned(2) == 0x00 && unsigned(3) == 0x2A)
    val bmp = ascii(0, 2) == "BM"
    val declaredImage = contentType?.substringBefore(';')?.trim()?.startsWith("image/", ignoreCase = true) == true
    val prefix = ascii(0, minOf(size, 32)).trimStart().lowercase()
    val looksLikeErrorDocument = prefix.startsWith("<") || prefix.startsWith("{") || prefix.startsWith("[")
    return jpeg || png || gif || webp || avifOrHeif || jpegXl || tiff || bmp || (declaredImage && !looksLikeErrorDocument)
}
