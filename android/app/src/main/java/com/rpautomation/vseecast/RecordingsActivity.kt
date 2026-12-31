// VseeCast — channels and timers page, served by the box, shown inside the app.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

class RecordingsActivity : Activity() {

    private var web: WebView? = null

    /** Hands the page the PIN already entered in the app. Only the box's own page is ever loaded. */
    private class Bridge(private val pin: String) {
        @JavascriptInterface fun pin(): String = pin
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val base = ShareClient.base(intent.getStringExtra(ViewerActivity.EXTRA_HOST) ?: return finish())
        val w = WebView(this)
        web = w
        w.setBackgroundColor(Color.parseColor("#0F2A44"))
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.allowFileAccess = false
        w.webChromeClient = WebChromeClient()
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                !request.url.toString().startsWith("$base/")
        }
        w.addJavascriptInterface(Bridge(intent.getStringExtra(ViewerActivity.EXTRA_PIN) ?: ""), "VseeApp")
        setContentView(w)
        w.loadUrl("$base/#rec")
    }

    override fun onDestroy() {
        web?.destroy()
        super.onDestroy()
    }
}
