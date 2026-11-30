package com.kriptoalarm.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                return loader.shouldInterceptRequest(u)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                if (u.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "NativeBridge")
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        try { WatchService.start(this) } catch (_: Throwable) {}
        askPermissions()
    }

    private fun askPermissions() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        askBattery()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        askBattery()
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }
        } catch (_: Exception) {
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun saveConfig(minutes: Double, pct: Double, midas: String) {
            Config.save(applicationContext, minutes, pct, midas)
        }

        @JavascriptInterface
        fun askPermissions() {
            runOnUiThread { this@MainActivity.askPermissions() }
        }

        @JavascriptInterface
        fun getAlerts(): String = Config.alerts(applicationContext)

        // ---- Sanal simülatör (mantık Sim.kt'de, WebView sadece ekran) ----

        /** Tüm simülatör durumu JSON: cfg, cash, fx, equity, perBuy, pos, hist, log, eq... */
        @JavascriptInterface
        fun getSim(): String = Sim.get(applicationContext).json()

        /** restart=true: bakiyeyi de uygular ve baştan başlar. false: sadece N / kâr / zarar / komisyon. */
        @JavascriptInterface
        fun simConfig(startBal: Double, maxPos: Double, tp: Double, sl: Double, fee: Double, restart: Boolean) {
            Sim.get(applicationContext).configure(startBal, maxPos.toInt(), tp, sl, fee, restart)
        }

        @JavascriptInterface
        fun simToggle(on: Boolean) {
            Sim.get(applicationContext).setOn(on)
        }

        @JavascriptInterface
        fun simReset() {
            Sim.get(applicationContext).reset()
        }

        /** Manuel sanal al/sat (sadece Midas). Dönen metin ekranda toast olarak gösterilir. */
        @JavascriptInterface
        fun simBuy(sym: String): String = Sim.get(applicationContext).manualBuy(sym)

        @JavascriptInterface
        fun simSell(sym: String): String = Sim.get(applicationContext).manualSell(sym)
    }

    override fun onPause() {
        super.onPause()
        web.onPause()
        web.pauseTimers()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        web.resumeTimers()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
