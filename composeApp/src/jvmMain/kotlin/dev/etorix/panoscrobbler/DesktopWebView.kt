package dev.etorix.panoscrobbler

import dev.etorix.panoscrobbler.utils.DesktopStuff
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow

object DesktopWebView {

    @Volatile
    var loaded = false
        private set

    @Volatile
    var inited = false
        private set

    private val lock = Any()
    private var thread: Thread? = null
    private var currentExited: CompletableDeferred<Unit>? = null
    private var closingExited: CompletableDeferred<Unit>? = null
    private var callbackUrlAndCookies: MutableSharedFlow<Pair<String, Map<String, String>>>? = null

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            val activeThread = synchronized(lock) {
                if (inited) {
                    quit()
                    thread
                } else {
                    null
                }
            }

            // Native quit is asynchronous, so wait for its event loop to finish.
            activeThread?.takeIf { it.isAlive }?.join()
        })
    }

    @Suppress("UnsafeDynamicallyLoadedCode")
    fun load() {
        synchronized(lock) {
            if (loaded) return
            System.load(DesktopStuff.getLibraryPath("native_webview"))
            loaded = true
        }
    }

    fun init() {
        synchronized(lock) {
            initLocked()
        }
    }

    private fun initLocked() {
        if (inited) return
        inited = true
        val exited = CompletableDeferred<Unit>()
        currentExited = exited
        // Start the event loop in a separate thread
        thread = Thread {
            try {
                startEventLoop()
            } finally {
                synchronized(lock) {
                    inited = false
                    if (thread === Thread.currentThread()) thread = null
                    if (currentExited === exited) currentExited = null
                    if (closingExited === exited) closingExited = null
                }
                exited.complete(Unit)
            }
        }.apply {
            name = "WebviewEventLoopThread"
            start()
        }
    }

    suspend fun ensureInited(flow: MutableSharedFlow<Pair<String, Map<String, String>>>) {
        if (!loaded) return
        while (true) {
            val pendingClose = synchronized(lock) {
                if (DesktopStuff.IS_WINDOWS) {
                    val waitFor = closingExited ?: if (inited) {
                        callbackUrlAndCookies = null
                        closingExited = currentExited
                        close()
                        closingExited
                    } else {
                        null
                    }
                    if (waitFor != null) {
                        waitFor
                    } else {
                        callbackUrlAndCookies = flow
                        initLocked()
                        null
                    }
                } else {
                    callbackUrlAndCookies = flow
                    initLocked()
                    null
                }
            } ?: return
            pendingClose.await()
        }
    }

    fun closeP(ownerFlow: MutableSharedFlow<Pair<String, Map<String, String>>>? = null) {
        synchronized(lock) {
            if (ownerFlow != null && callbackUrlAndCookies !== ownerFlow) return
            callbackUrlAndCookies = null
            if (!inited) return
            if (DesktopStuff.IS_WINDOWS) {
                if (closingExited != null) return
                closingExited = currentExited
            }
            close()
        }
    }

    // jni callbacks

    @JvmStatic
    fun onCallback(url: String, cookies: Array<String>) {
        val cookiesMap = cookies.associate {
            val [name, value] = it.split("=", limit = 2)
            name to value
        }
        synchronized(lock) { callbackUrlAndCookies }?.tryEmit(url to cookiesMap)
    }

    @JvmStatic
    private external fun startEventLoop()

    @JvmStatic
    external fun launchWebView(
        url: String,
        callbackPrefix: String,
        cookiesUrl: String,
        dataDir: String,
        proxyType: Int,
        proxyHost: String,
        proxyPort: Int,
    )

    @JvmStatic
    private external fun close()

    @JvmStatic
    private external fun quit()
}
