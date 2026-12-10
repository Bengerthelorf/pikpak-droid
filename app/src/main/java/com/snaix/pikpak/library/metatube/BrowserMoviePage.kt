package com.snaix.pikpak.library.metatube

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.snaix.pikpak.settings.mobileAgent
import com.snaix.pikpak.workspace.Page
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONTokener

// Only after an explicit browser retry. Use Chromium's own network stack and cookie
// store for the document. No images, player, external scripts, JS bridge or polling.
internal object BrowserMoviePage {
    private val main = Handler(Looper.getMainLooper())

    @Synchronized
    fun read(app: Context, address: String): String {
        check(Looper.myLooper() != Looper.getMainLooper())
        val host = Uri.parse(address).authority
        val result = CompletableFuture<String>()
        var page: WebView? = null
        fun allowed(uri: Uri) = uri.scheme == "https" && uri.authority == host
        main.post {
            if (result.isDone) return@post
            try {
                val web = WebView(app)
                page = web
                web.settings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                    blockNetworkImage = true
                    mobileAgent(app)?.let { userAgentString = it }
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
                web.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                        !request.isForMainFrame || !allowed(request.url)

                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        if (request.isForMainFrame && allowed(request.url)) null
                        else WebResourceResponse("text/plain", "UTF-8", null)

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                        if (!request.isForMainFrame) return
                        val challenge = error.responseHeaders.any { it.key.equals("cf-mitigated", true) && it.value == "challenge" }
                        result.completeExceptionally(MetaTubeFailure(error.statusCode, site = true, verification = challenge,
                            challenge = DeviceSource.MissAv.takeIf { challenge }))
                    }

                    @android.annotation.SuppressLint("SetJavaScriptEnabled")
                    override fun onPageFinished(view: WebView, url: String) {
                        if (result.isDone || !allowed(Uri.parse(url))) return
                        // Page scripts were disabled while loading. Read only the bounded document.
                        view.settings.javaScriptEnabled = true
                        view.evaluateJavascript("document.documentElement.outerHTML.slice(0,2097152)") { json ->
                            result.complete(json ?: "null")
                        }
                    }
                }
                web.loadUrl(address)
            } catch (error: Exception) {
                result.completeExceptionally(error)
            }
        }
        return try {
            JSONTokener(result.get(15, TimeUnit.SECONDS)).nextValue() as? String ?: throw IOException("Missing document")
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (_: TimeoutException) {
            throw SocketTimeoutException()
        } finally {
            result.cancel(false)
            main.post { page?.apply { stopLoading(); destroy() } }
        }
    }
}
