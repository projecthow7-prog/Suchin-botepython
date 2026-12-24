package com.keepalive.app.browser.service

import com.keepalive.app.browser.inspector.GoogleOAuthEvent
import com.keepalive.app.browser.inspector.InspectorMessageBridge
import com.keepalive.app.browser.session.ManagedBrowserSession
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings

class GeckoManagedSession(
    override val tabId: String,
    runtime: GeckoRuntime,
    initialDesktopMode: Boolean,
    private val onMetadataChanged: (
        url: String?,
        title: String?,
        isLoading: Boolean?,
        progress: Int?,
        canGoBack: Boolean?,
        canGoForward: Boolean?
    ) -> Unit,
    private val onHistoryVisit: (url: String, title: String) -> Unit,
    private val onGoogleOAuthDetected: (GoogleOAuthEvent) -> Unit
) : ManagedBrowserSession {

    val geckoSession: GeckoSession

    @Volatile
    private var lastKnownUrl: String = "https://www.google.com"

    @Volatile
    private var lastKnownTitle: String = "New Tab"

    @Volatile
    private var closed: Boolean = false

    init {
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .userAgentMode(
                if (initialDesktopMode) {
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                }
            )
            .build()

        geckoSession = GeckoSession(settings).apply {
            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(session: GeckoSession, title: String?) {
                    val cleanTitle = title?.takeIf { it.isNotBlank() } ?: lastKnownUrl
                    lastKnownTitle = cleanTitle
                    onMetadataChanged(null, cleanTitle, null, null, null, null)
                }
            }

            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) {
                    if (url.isNotBlank() && !url.startsWith("javascript:")) {
                        lastKnownUrl = url
                        onMetadataChanged(url, null, true, 10, null, null)
                    }
                }

                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    onMetadataChanged(null, null, progress < 100, progress, null, null)
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    onMetadataChanged(null, null, false, 100, null, null)
                    if (success && lastKnownUrl.startsWith("http")) {
                        onHistoryVisit(lastKnownUrl, lastKnownTitle)
                    }
                }
            }

            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                    onMetadataChanged(null, null, null, null, canGoBack, null)
                }

                override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                    onMetadataChanged(null, null, null, null, null, canGoForward)
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny> {
                    val oauth = InspectorMessageBridge.detectGoogleOAuthFromNavigation(
                        url = request.uri,
                        referrerUrl = request.triggerUri
                    )
                    if (oauth != null) {
                        onGoogleOAuthDetected(oauth)
                    }
                    return GeckoResult.allow()
                }
            }
        }
        geckoSession.open(runtime)
    }

    override fun loadUrl(url: String) {
        if (closed) return
        lastKnownUrl = url
        geckoSession.loadUri(url)
    }

    override fun reload() {
        if (closed) return
        geckoSession.reload()
    }

    override fun stop() {
        if (closed) return
        geckoSession.stop()
    }

    override fun goBack() {
        if (closed) return
        geckoSession.goBack()
    }

    override fun goForward() {
        if (closed) return
        geckoSession.goForward()
    }

    override fun setDesktopMode(enabled: Boolean) {
        if (closed) return
        geckoSession.settings.userAgentMode = if (enabled) {
            GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
        } else {
            GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        }
        geckoSession.reload()
    }

    override fun setActive(active: Boolean) {
        if (closed) return
        geckoSession.setActive(active)
    }

    override fun triggerHeartbeat() {
        if (closed) return
        geckoSession.loadUri(
            "javascript:(function(){try{window.__keepAliveBeat=Date.now();window.dispatchEvent(new CustomEvent('keepalive:heartbeat',{detail:{ts:window.__keepAliveBeat}}));}catch(e){}})();"
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        geckoSession.close()
    }
}
