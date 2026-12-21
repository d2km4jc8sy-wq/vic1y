package com.example.s1client.feature_network

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.example.s1client.BuildConfig
import com.example.s1client.data.api.RetrofitClient
import com.example.s1client.data.api.WafGate
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 站点人机验证页（2026-12-21）。
 *
 * 把被 WAF 拦截的地址原样交给系统 WebView 加载：网站会自己弹出滑块验证，
 * 由用户本人手动完成；通过后网站发放放行 Cookie，这里把它们同步回
 * RetrofitClient 的 CookieJar，然后结束并把结果交回 [WafGate]。
 *
 * 不做任何自动拖动 / 轨迹模拟 / 验证参数伪造。
 */
class WafVerifyActivity : Activity() {

    companion object {
        const val EXTRA_URL = "waf_url"
        private const val TAG = "WafVerify"
        private const val DEFAULT_URL = "https://stage1st.com/2b/"

        private const val CHECK_JS = """(function(){
  try{
    var html = document.documentElement ? document.documentElement.outerHTML : '';
    var waf = !!document.getElementById('captcha-element')
        || !!document.getElementById('h5_captcha-element')
        || html.indexOf('waf_nc_h5') >= 0
        || html.indexOf('aliyunCaptcha') >= 0
        || html.indexOf('CF_APP_WAF') >= 0
        || html.indexOf('_waf_is_mobile') >= 0;
    return JSON.stringify({waf: waf, len: html.length, title: document.title || ''});
  }catch(e){
    return JSON.stringify({waf: true, len: 0, title: '', err: String(e)});
  }
})()"""
    }

    private lateinit var webView: WebView
    private var finished = false
    private var pageChecks = 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val dm = resources.displayMetrics
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E0F12.toInt())
            fitsSystemWindows = true
        }

        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(8), dp(10))
        }
        val title = TextView(this).apply {
            text = "人机验证"
            setTextColor(0xFFF2F3F5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancel = TextView(this).apply {
            text = "取消"
            setTextColor(0xFFA9B0BA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { cancelAndFinish() }
        }
        titleBar.addView(title)
        titleBar.addView(cancel)

        val hint = TextView(this).apply {
            text = "站点要求完成滑块验证。请在下方页面按提示拖动滑块，通过后会自动返回。"
            setTextColor(0xFF8E96A1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF15171B.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val s: WebSettings = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.cacheMode = WebSettings.LOAD_DEFAULT
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // 一律在 WebView 内继续加载（验证后会跳回目标地址）
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!finished) checkPage(view, url)
            }
        }

        root.addView(titleBar)
        root.addView(hint)
        root.addView(webView)
        setContentView(root)

        load()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        finished = false
        pageChecks = 0
        load()
    }

    private fun targetUrl(): String {
        val raw = intent.getStringExtra(EXTRA_URL).orEmpty()
        return if (raw.startsWith("https://stage1st.com/") || raw.startsWith("https://www.stage1st.com/")) {
            raw
        } else {
            DEFAULT_URL
        }
    }

    private fun load() {
        val url = targetUrl()
        Log.i(TAG, "load verification url=${url.take(120)}")
        logCookieNames("before-load")
        webView.loadUrl(url)
    }

    private fun logCookieNames(tag: String) {
        val raw = runCatching { CookieManager.getInstance().getCookie("https://stage1st.com/2b/") }.getOrNull().orEmpty()
        val names = raw.split(";").mapNotNull { it.substringBefore('=').trim().ifEmpty { null } }
        // 只记录 Cookie 名字，不记录值
        Log.i(TAG, "cookies[$tag]=${names.joinToString(",")}")
    }

    private fun checkPage(view: WebView?, url: String?) {
        if (finished) return
        pageChecks++
        view?.evaluateJavascript(CHECK_JS) { raw ->
            if (finished) return@evaluateJavascript
            val jsonStr = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
            val o = runCatching { JSONObject(jsonStr.orEmpty()) }.getOrNull()
            val waf = o?.optBoolean("waf", true) ?: true
            val len = o?.optInt("len", 0) ?: 0
            val title = o?.optString("title", "").orEmpty()
            Log.i(TAG, "page check#$pageChecks waf=$waf len=$len title=$title url=${url?.take(100)}")
            if (!waf && len > 0) {
                onVerified(len)
            } else if (pageChecks >= 2) {
                // 验证页加载后的二次检查（防止首次 challenge 页面脚本还没注入完成时误判）
                view?.postDelayed({
                    if (!finished) {
                        view.evaluateJavascript(CHECK_JS) { raw2 ->
                            val j2 = runCatching { JSONTokener(raw2).nextValue() as? String }.getOrNull()
                            val o2 = runCatching { JSONObject(j2.orEmpty()) }.getOrNull()
                            val waf2 = o2?.optBoolean("waf", true) ?: true
                            val len2 = o2?.optInt("len", 0) ?: 0
                            Log.i(TAG, "recheck waf=$waf2 len=$len2")
                            if (!waf2 && len2 > 0) onVerified(len2)
                        }
                    }
                }, 500)
            }
        }
    }

    private fun onVerified(pageLen: Int) {
        if (finished) return
        finished = true
        logCookieNames("after-verify")
        val raw = runCatching { CookieManager.getInstance().getCookie("https://stage1st.com/2b/") }.getOrNull()
        val merged = RetrofitClient.syncWafCookiesFromWebView(raw)
        Log.i(TAG, "verified pageLen=$pageLen mergedWafCookies=$merged")
        runCatching { CookieManager.getInstance().flush() }
        WafGate.onActivityFinished(true)
        finish()
    }

    private fun cancelAndFinish() {
        if (!finished) {
            finished = true
            WafGate.onActivityFinished(false)
        }
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        cancelAndFinish()
    }

    override fun onDestroy() {
        if (!finished && isFinishing) {
            finished = true
            WafGate.onActivityFinished(false)
        }
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
