package com.example.s1client.data.api

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.s1client.feature_network.WafVerifyActivity
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 站点人机验证闸门（2026-12-21）。
 *
 * 背景：stage1st.com 接入阿里云 ESA WAF 后，非浏览器客户端（OkHttp）的请求会被返回
 * 一张滑块验证 HTML（HTTP 200，Server: ESA，X-Tengine-Error: denied by http_security_level），
 * 而不是论坛 JSON。
 *
 * 处理方式：检测到挑战页时，弹出 [WafVerifyActivity] 用系统 WebView 原样加载站点页面，
 * 由用户本人手动完成滑块的验证；通过后网站会下发放行 Cookie，把它同步进 OkHttp 的
 * CookieJar 后自动重试原请求。这里只负责编排，不做任何验证绕过。
 */
object WafGate {
    private const val TAG = "WafGate"
    const val VERIFY_TIMEOUT_SEC = 180L

    private val lock = Object()
    private var inFlight: CountDownLatch? = null
    private var inFlightResult = false

    /** 仅当响应是 WAF 挑战页（而非论坛内容 / JSON）时返回 true */
    fun looksLikeChallenge(resp: Response): Boolean {
        if (resp.header("X-Tengine-Error")?.contains("http_security_level", ignoreCase = true) == true) {
            return true
        }
        val ct = resp.header("Content-Type").orEmpty()
        if (!ct.contains("text/html", ignoreCase = true)) return false
        val body = runCatching { resp.peekBody(64L * 1024).string() }.getOrNull() ?: return false
        return body.contains("waf-nc-h5-mask") ||
            body.contains("aliyunCaptcha") ||
            body.contains("_waf_is_mobile") ||
            body.contains("CF_APP_WAF")
    }

    /**
     * 阻塞调用线程，直到用户完成（或取消/超时）人机验证。
     * 同一时刻只弹一个验证页，其余被拦截的并发请求一起等待同一个结果。
     */
    fun requestVerification(context: Context, url: String): Boolean {
        var latch: CountDownLatch
        var owner = false
        synchronized(lock) {
            val cur = inFlight
            if (cur != null) {
                latch = cur
            } else {
                latch = CountDownLatch(1)
                inFlight = latch
                inFlightResult = false
                owner = true
            }
        }
        if (owner) {
            Log.i(TAG, "WAF challenge detected, launching verification")
            try {
                val intent = Intent(context, WafVerifyActivity::class.java)
                    .putExtra(WafVerifyActivity.EXTRA_URL, url)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "launch WafVerifyActivity failed", e)
                finishLatch(latch, false)
                return false
            }
        }
        return try {
            val done = latch.await(VERIFY_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!done) {
                Log.w(TAG, "verification wait timeout")
                synchronized(lock) {
                    if (inFlight === latch) {
                        inFlight = null
                        inFlightResult = false
                    }
                }
                false
            } else {
                synchronized(lock) { inFlightResult }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** 由验证页在结束（成功 / 取消 / 返回）时调用 */
    fun onActivityFinished(success: Boolean) {
        Log.i(TAG, "verification finished success=$success")
        synchronized(lock) {
            val l = inFlight ?: return
            inFlightResult = success
            inFlight = null
            l.countDown()
        }
    }

    private fun finishLatch(latch: CountDownLatch, success: Boolean) {
        synchronized(lock) {
            if (inFlight === latch) {
                inFlightResult = success
                inFlight = null
            }
        }
        latch.countDown()
    }
}

/** 站点人机验证未完成 / 未通过。继承 IOException，未单独处理时按网络错误展示。 */
class WafChallengeException(message: String = "需要完成站点人机验证") : IOException(message)
