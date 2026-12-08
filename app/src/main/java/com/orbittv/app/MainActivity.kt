package com.orbittv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * ORBIT TV — مشروع Android جديد بالكامل (صفر كود منقول من أي مشروع سابق)،
 * مبني خطوة خطوة حسب توجيه المستخدم المباشر. هاي الخطوة: شاشة الهوم بنظام
 * Plex (شريط جانبي + بانر رئيسي + صفوف بوسترات ببيانات تجريبية)، لسا بدون أي
 * منطق Xtream/تسجيل دخول حقيقي ولا مشغّل فيديو.
 *
 * تمت إضافة تجاوز ترجمة WebView الداخلية لمفاتيح الريموت (dispatchKeyEvent
 * أسفل) بالذات بهاي الخطوة، كتابة جديدة بالكامل (مش كود منقول) بس بنفس
 * الأسلوب المثبت نجاحه بمشاريع سابقة: بدونها التنقل بالريموت جوا WebView غير
 * موثوق على هاي الفئة من أجهزة أندرويد TV، وهذا قيد تقني حقيقي، مش تصميم بديل.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        setContentView(web)
        hideBars()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowUniversalAccessFromFileURLs = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.webViewClient = WebViewClient()
        web.loadUrl("file:///android_asset/index.html")
    }

    // قائمة سماح ضيقة ومحددة لأزرار التنقل فقط (D-Pad/OK) — نكتب حدث
    // KeyboardEvent بأنفسنا ونبعته مباشرة لـdocument، متجاوزين ترجمة WebView
    // الداخلية لـKeyEvent->DOM (غير موثوقة على هالفئة من الأجهزة)، بدل تمرير
    // الحدث الأصلي لـWebView. أي كود زر غير مُدرج هون (أحرف/أرقام الكتابة
    // الفعلية) يمر بطريقه العادي لصفحة الويب، فالكتابة بحقول النص لاحقًا لن
    // تتأثر.
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP,
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_CENTER,
            android.view.KeyEvent.KEYCODE_ENTER,
            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
            android.view.KeyEvent.KEYCODE_MENU,
            android.view.KeyEvent.KEYCODE_INFO,
            android.view.KeyEvent.KEYCODE_GUIDE -> {
                if (!web.hasFocus()) web.requestFocus()
                try {
                    web.evaluateJavascript(
                        "(function(){ if(window.onNativeNavKey) window.onNativeNavKey(" +
                            event.keyCode + "," + event.action + "); })();",
                        null
                    )
                } catch (ignored: Throwable) { }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // زر "رجوع" إله مسار أندرويد خاص (onBackPressed)، منفصل عن أزرار D-Pad
    // أعلاه عمدًا. نسأل صفحة الويب أولًا: إذا عندها شاشة/قائمة فرعية مفتوحة
    // قدرت تسكّرها بنفسها (مثلًا شاشة الإعدادات)، وإلا نطبّق سلوك أندرويد
    // الافتراضي (إغلاق التطبيق).
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        try {
            web.evaluateJavascript(
                "(function(){ return (window.onNativeBackKey ? (window.onNativeBackKey() ? '1' : '0') : '0'); })();"
            ) { result ->
                if (result != "\"1\"") {
                    runOnUiThread { super.onBackPressed() }
                }
            }
        } catch (ignored: Throwable) {
            super.onBackPressed()
        }
    }

    private fun hideBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }
}
