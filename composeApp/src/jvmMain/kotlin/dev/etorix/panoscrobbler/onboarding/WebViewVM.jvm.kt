package dev.etorix.panoscrobbler.onboarding

import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.DesktopWebView
import dev.etorix.panoscrobbler.api.Requesters
import dev.etorix.panoscrobbler.pref.MainPrefs
import dev.etorix.panoscrobbler.utils.DesktopStuff

actual fun WebViewVM.platformClear() {
    DesktopWebView.closeP(callbackUrlAndCookies)
}

actual fun WebViewVM.platformInit() {
    val proxy = Requesters.proxy.value
    if (proxy.type == MainPrefs.ProxySettings.Type.SOCKS5 && proxy.hasAuth && DesktopStuff.IS_WINDOWS) {
        startProxyRelay(proxy)
    }

    try {
        DesktopWebView.load()
        if (!DesktopStuff.IS_WINDOWS) {
            DesktopWebView.init()
        }
    } catch (e: UnsatisfiedLinkError) {
        Logger.e(e) { "WebView unavailable" }
        loginState.value = WebViewLoginState.Unavailable
    }
}