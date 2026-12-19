package com.agentik8.maxcloud

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.view.WindowManager

/**
 * VK ID CAPTCHA displayed inside the app. The page itself performs the challenge;
 * the bridge only returns the success_token produced by VK's check response.
 */
class CaptchaActivity : AppCompatActivity() {
    private var webView: WebView? = null
    private var completed = false
    private var useMessageListener = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        val captchaUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (!isAllowedCaptchaUrl(captchaUrl)) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 8, 16, 8)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Проверка безопасности VK ID"
            textSize = 18f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            text = "Отмена"
            setOnClickListener {
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            text = "Пройдите проверку. После подтверждения приложение автоматически продолжит вход."
            textSize = 14f
        })
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        root.addView(progress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val web = WebView(this)
        webView = web
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.javaScriptCanOpenWindowsAutomatically = false
        web.settings.setSupportMultipleWindows(false)
        // Капче не нужен доступ к файлам и смешанному содержимому.
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        if (android.os.Build.VERSION.SDK_INT >= 26) web.settings.safeBrowsingEnabled = true
        web.settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        // Предпочитаем мост, который принимает сообщения только от id.vk.ru;
        // обычный JavascriptInterface доступен любому кадру страницы.
        useMessageListener = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        if (useMessageListener) {
            WebViewCompat.addWebMessageListener(
                web,
                "AndroidCaptcha",
                setOf("https://id.vk.ru"),
            ) { _, message: WebMessageCompat, _, _, _ ->
                message.data?.let { deliverToken(it) }
            }
        } else {
            web.addJavascriptInterface(CaptchaBridge(), "AndroidCaptcha")
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) android.view.View.GONE else android.view.View.VISIBLE
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && isTrustedCaptchaPage(url)) {
                    view?.evaluateJavascript(interceptScript(), null)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                // Keep the challenge in this WebView; do not hand navigation to another browser.
                return request.isForMainFrame && (uri.scheme != "https" ||
                    (uri.host != "id.vk.ru" && uri.host != "vk.ru" && uri.host != "login.vk.ru"))
            }
        }
        root.addView(web, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        web.loadUrl(captchaUrl)
    }

    private fun isAllowedCaptchaUrl(value: String): Boolean {
        return try {
            val uri = android.net.Uri.parse(value)
            uri.scheme == "https" && uri.host == "id.vk.ru" &&
                uri.path == "/not_robot_captcha" && !uri.getQueryParameter("session_token").isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    private fun isTrustedCaptchaPage(value: String): Boolean {
        return try {
            val uri = android.net.Uri.parse(value)
            uri.scheme == "https" && (uri.host == "id.vk.ru" || uri.host == "vk.ru" ||
                uri.host == "login.vk.ru")
        } catch (_: Exception) {
            false
        }
    }

    private fun deliverToken(token: String) {
        if (token.isBlank() || token.length > 16_384 || token.any { it.isWhitespace() }) return
        runOnUiThread {
            if (completed || isFinishing) return@runOnUiThread
            completed = true
            setResult(Activity.RESULT_OK, intent.putExtra(EXTRA_TOKEN, token))
            finish()
        }
    }

    private inner class CaptchaBridge {
        @JavascriptInterface
        fun onCaptchaSuccess(token: String) {
            deliverToken(token)
        }
    }

    private fun interceptScript(): String {
        val send = if (useMessageListener) {
            "AndroidCaptcha.postMessage(token);"
        } else {
            "AndroidCaptcha.onCaptchaSuccess(token);"
        }
        return INTERCEPT_SCRIPT.replace("__SEND__", send)
    }

    override fun onDestroy() {
        webView?.apply {
            stopLoading()
            if (!useMessageListener) removeJavascriptInterface("AndroidCaptcha")
            destroy()
        }
        // Не оставляем cookie и данные VK после проверки.
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        webView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "captcha_url"
        const val EXTRA_TOKEN = "captcha_token"

        // Capture the real token returned by VK's captchaNotRobot.check call.
        // No token is fabricated and no external solving service is involved.
        private val INTERCEPT_SCRIPT = """
            (function() {
                if (window.__maxCaptchaHooked) return;
                window.__maxCaptchaHooked = true;
                function deliver(data) {
                    try {
                        var token = data && data.response && data.response.success_token;
                        if (typeof token === 'string' && token.length > 0) {
                            __SEND__
                        }
                    } catch (e) {}
                }
                var open = XMLHttpRequest.prototype.open;
                var send = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__maxCaptchaUrl = String(url || '');
                    return open.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    var xhr = this;
                    if (xhr.__maxCaptchaUrl.indexOf('captchaNotRobot.check') >= 0) {
                        xhr.addEventListener('load', function() {
                            try { deliver(JSON.parse(xhr.responseText)); } catch (e) {}
                        });
                    }
                    return send.apply(this, arguments);
                };
                if (window.fetch) {
                    var fetchOriginal = window.fetch;
                    window.fetch = function() {
                        var input = arguments[0];
                        var url = typeof input === 'string' ? input : (input && input.url) || '';
                        var result = fetchOriginal.apply(this, arguments);
                        if (String(url).indexOf('captchaNotRobot.check') >= 0) {
                            result.then(function(response) {
                                response.clone().json().then(deliver).catch(function() {});
                            }).catch(function() {});
                        }
                        return result;
                    };
                }
            })();
        """.trimIndent()
    }
}
