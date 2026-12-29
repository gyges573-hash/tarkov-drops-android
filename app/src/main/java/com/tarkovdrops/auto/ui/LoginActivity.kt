package com.tarkovdrops.auto.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tarkovdrops.auto.data.AppPrefs
import com.tarkovdrops.auto.databinding.ActivityLoginBinding
import com.tarkovdrops.auto.webview.TwitchConfig

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private var notifiedLoginSuccess = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnLoginDone.setOnClickListener {
            CookieManager.getInstance().flush()
            finish()
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webViewLogin, true)

        binding.webViewLogin.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        binding.webViewLogin.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressLogin.progress = newProgress
                binding.progressLogin.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }

        binding.webViewLogin.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase() ?: ""
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (!notifiedLoginSuccess && TwitchConfig.isLoggedIn()) {
                    notifiedLoginSuccess = true
                    AppPrefs(this@LoginActivity).hasTwitchSession = true
                    binding.tvLoginHeader.text = "로그인 완료! 오른쪽 '완료' 버튼을 누르세요"
                    Toast.makeText(
                        this@LoginActivity,
                        "트위치 로그인 확인됨! 완료 버튼을 눌러 돌아가세요.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.webViewLogin.loadUrl(TwitchConfig.TWITCH_LOGIN_URL)
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        binding.webViewLogin.destroy()
        super.onDestroy()
    }
}
