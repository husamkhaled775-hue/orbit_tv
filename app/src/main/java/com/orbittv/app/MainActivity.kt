package com.orbittv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import android.os.Handler
import android.os.Looper
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media as VlcMedia
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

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
 *
 * هاي الخطوة (ربط Xtream Codes الحقيقي): أضفنا (1) تخزين بيانات تسجيل الدخول
 * (سيرفر/يوزر/باسورد) مشفّرة على الجهاز، و(2) بروكسي شبكة داخلي (proxy.local
 * عبر shouldInterceptRequest) يمرر طلبات player_api.php الحقيقية — ضروري لأن
 * صفحة الويب محمّلة من file:// ومعظم سيرفرات Xtream الحقيقية ما بترجع ترويسات
 * CORS أصلًا، فـfetch مباشر من الصفحة بينرفض بالمتصفح حتى لو نجح على مستوى
 * الشبكة فعليًا. هاد قيد تقني مؤكّد (نفس الدرس المستفاد بمشاريع سابقة)، مش
 * اختيار تصميم، وكتابته هون جديدة بالكامل.
 */
class MainActivity : Activity() {

    // تخزين آمن لبيانات تسجيل دخول Xtream فقط (سيرفر/يوزر/باسورد) — أي بيانات
    // أخرى (تاريخ انتهاء الاشتراك، الكتالوج المؤقت) مش حسّاسة فبتتخزّن عاديًا
    // بـlocalStorage من جافاسكربت مباشرة، ما إلها داعي تمر هون
    private val plain by lazy { getSharedPreferences("plain", Context.MODE_PRIVATE) }
    private val securePrefs: SharedPreferences by lazy {
        val mk = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            this, "secure", mk,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
    private fun putS(k: String, v: String) {
        try { securePrefs.edit().putString(k, v).apply(); plain.edit().remove(k).apply() }
        catch (e: Exception) { try { plain.edit().putString(k, v).apply() } catch (e2: Exception) { } }
    }
    private fun getS(k: String): String {
        try { val r = securePrefs.getString(k, null); if (r != null) return r } catch (e: Exception) { }
        return try { plain.getString(k, "") ?: "" } catch (e: Exception) { "" }
    }
    private fun removeS(k: String) {
        try { securePrefs.edit().remove(k).apply() } catch (e: Exception) { }
        try { plain.edit().remove(k).apply() } catch (e: Exception) { }
    }

    // قاعدة بيانات الكتالوج الضخم (قنوات/أفلام/مسلسلات) — راجع CatalogDb.kt
    // وCatalogImport.kt لتفاصيل التخزين المفهرس والاستيراد بخيط خلفي
    private val catalogDb: CatalogDb by lazy { CatalogDb(this) }

    // قاعدة بيانات دليل البرامج (EPG) من xmltv.php — راجع EpgDb.kt وEpgImport.kt
    private val epgDb: EpgDb by lazy { EpgDb(this) }

    private lateinit var web: WebView
    // حاوية FrameLayout الجذرية (playerView/vlcVideoLayout/vlcCurtain/web كلهن
    // أبناء مباشرين فيها) — لازم تكون حقل صف (مش val محلي جوا onCreate) عشان
    // setLivePreviewRectFrac يقدر يقرأ أبعادها الحقيقية بالبكسل وقت التشغيل
    // (راجع تعليق setLivePreviewRectFrac تحت لسبب استخدام أبعاد root الحقيقية
    // بدل devicePixelRatio من الجافاسكربت)
    private lateinit var root: FrameLayout

    // ---------------- مشغّل فيديو حقيقي (ExoPlayer/Media3) ----------------
    // PlayerView يقعد تحت WebView بنفس حاوية FrameLayout (مش Activity منفصلة):
    // هيك نفس البنية الحالية (شاشة وحدة، كل التنقل بالـD-pad والـBack عبر نفس
    // dispatchKeyEvent/onBackPressed) تضل شغالة متل ما هي، وواجهة الـHTML
    // (شريط EPG، أزرار التحكم...) تقعد فوق الفيديو كطبقة شفافة. WebView نفسه
    // لازم يصير خلفيته شفافة وقت التشغيل حتى الفيديو يبين من تحته — هاد بالضبط
    // قيد تقني حقيقي بمعمارية "WebView فوق فيديو أصلي"، مش اختيار تصميم.
    private var exo: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private var playerRequestGen = 0
    // أي محرّك فعليًا شغّال حاليًا لشاشة الأفلام/المسلسلات (VOD) — يتحدّد من
    // startPlaybackVlc أو startPlaybackExoVod تحت. طلب صريح من المستخدم:
    // زر تبديل يدوي لمحرّك التشغيل (Settings) + تحويل تلقائي عند الفشل.
    // pausePlayback/resumePlayback/seekPlayback/seekByPlayback (تحت) كانت
    // دايمًا توجّه لـvlcPlayer فقط (البث المباشر ما إله Pause/Seek حقيقي
    // أصلًا، فكان آمن) — هلأ لازم توجّه حسب هاد العلم بدل ما تفترض VLC دايمًا.
    private var vodUsingExo = false

    // ---------------- محرك تشغيل ثاني مدمج: VLC (الأفلام/المسلسلات فقط —
    // المرحلة الأولى) ----------------
    // طلب صريح من المستخدم بعد ما شاف تطبيق مرجعي (Plex) بيدمج VLC جوا نفس
    // التطبيق (مكتبة، مش تطبيق خارجي منفصل عبر Intent زي يلي بنيناه قبل
    // بـopenExternalPlayer فوق). libVLC بتفك تشفير كل أنواع الصوت (AC3/EAC3
    // وغيرها) داخليًا عبر FFmpeg مدمج، وهاد بالضبط سبب مشكلة "صوت ناقص ببعض
    // الأفلام" يلي كانت موجودة بـExoPlayer على بعض الأجهزة — فرق حقيقي عن
    // تشغيل خارجي: البقاء جوا نفس التطبيق (شاشتنا، شريط التقدّم، استكمال
    // المشاهدة...) بدل فتح تطبيق تاني كليًا.
    // نطاق هاي المرحلة: الأفلام/المسلسلات بس (مصدر شكوى الصوت الأساسي) —
    // البث المباشر يضل بالضبط متل ما هو (ExoPlayer أو المشغّل الخارجي حسب
    // إعداد Settings الموجود أصلًا)، حتى ما نلمس شاشة EPG/overlay البث
    // المباشر هالمرحلة (مرحلة لاحقة منفصلة لو انصلحت هاي كويس).
    private val libVlc: LibVLC by lazy { LibVLC(this, arrayListOf("--no-sub-autodetect-file")) }
    private var vlcPlayer: VlcMediaPlayer? = null
    // قياس حقيقي لوقت بداية تشغيل الأفلام/المسلسلات: طلب صريح من المستخدم
    // بعد ما جرّبنا حلّين (تخفيف التخزين المؤقت، تلميح نوع الملف) وما قلّلوا
    // التأخير المحسوس (~5 ثواني) — بدل ما نكمّل نخمّن ونجرّب عشوائي، نقيس
    // فعليًا من لحظة استدعاء startPlaybackVlc لحد أول كادر حقيقي (حدث
    // Playing)، ونعرضها كنص تشخيصي صغير دائم على شاشة التشغيل (راجع
    // buildVlcDiagString وindex.html) حتى تقدر تبعتلي لقطة شاشة فيها الرقم
    // الحقيقي، بدل ما نعتمد بس على إحساسك بالوقت.
    private var vlcPlaybackStartedAtMs: Long = 0L
    private var vlcLastStartupMs: Long = -1L
    // قياس 1: startupMs (فوق) = من play() لحد أول كادر حقيقي (Playing).
    // بلاغ حقيقي: 6139ms كاملة. عشان نعرف وين بالضبط رايح هاد الوقت —
    // بالاتصال بالسيرفر نفسه (أول استجابة) ولا بتجميع البيانات بعد الاتصال —
    // نقيس كمان أول حدث Buffering يوصل (أول إشارة إنه libVLC اتصل وبلّش
    // يستقبل بيانات فعلية)، ونفصل الوقت لجزءين: connectMs (لحد أول Buffering)
    // وbufferMs (من هناك لحد Playing).
    private var vlcFirstBufferingAtMs: Long = 0L
    private var vlcLastConnectMs: Long = -1L
    private var vlcLastBufferMs: Long = -1L
    // bufferMs كان هو الغالب على startupMs (connectMs صغير جدًا) — يعني التأخير
    // مش بالاتصال بالسيرفر، بل بمرحلة تجميع البيانات بعد الاتصال. هاد ما يفرّق
    // بين سببين مختلفين تمامًا: (أ) خط الإنترنت/السيرفر ما يقدر يبعت البيانات
    // بسرعة كافية (مشكلة شبكة حقيقية، مش بالتطبيق)، أو (ب) البيانات توصل
    // بسرعة لكن libVLC/الجهاز يتأخر بمعالجتها. لمعرفة الفرق نقرأ إحصائيات VLC
    // نفسها (inputBitrate الفعلي بالكيلوبت/ث) لحظة ما يبلش التشغيل.
    private var vlcLastInputKbps: Float = -1f
    private var vlcLastDemuxKbps: Float = -1f
    private var vlcLastReadKB: Long = -1L
    // النتيجة الأخيرة طلعت inputKbps=0 demuxKbps=0 readKB=1 رغم bufferMs=6558 —
    // يعني لحظة أول كادر (Playing) VLC كان قرأ أقل من 1 ميجابايت من الملف
    // أصلًا. هاد ما يكفي لمعرفة هل البيانات كانت توصل بالتدريج طول الست
    // ثواني (مشكلة سرعة تحميل حقيقية) أو كانت شبه متجمدة لمعظم الوقت ثم
    // دفعة أخيرة (مؤشر على خطوة فهرسة/بحث بالملف قبل ما يبلش التشغيل الفعلي،
    // شائع بملفات mp4/mkv مش معدّة أصلًا للبث التدريجي). نسجل قراءة
    // demuxReadBytes كل نص ثانية طول مرحلة التجميع عشان نشوف شكل المنحنى.
    private val vlcReadTrace = mutableListOf<Long>()
    private var vlcStatsPollRunnable: Runnable? = null
    // trace500ms طلعت صفر بكل القراءات (0,0,0,0,0,0) طول bufferMs=3437 كاملة —
    // يعني demuxReadBytes من Media.Stats ما عم يترصد فعليًا بهاد الإصدار من
    // مكتبة libVLC (أو بهاد النوع من الملفات)، مش إنه فعلًا صفر بايت وصل. رقم
    // داخلي من libVLC ما نقدر نعتمد عليه هون. الحل: قياس مستقل تمامًا عن
    // libVLC — نطلب أول جزء من نفس رابط الفيديو مباشرة (HTTP عادي، بدون أي
    // علاقة بمحرك التشغيل) ونحسب كم ثانية استغرق وبأي سرعة فعلية، عشان نعرف
    // بشكل مؤكد هل سرعة خط الإنترنت/السيرفر فعلًا بطيئة لهاد الملف أو لأ.
    private var vlcLastRawProbeKBps: Float = -1f
    private var vlcLastRawProbeBytes: Long = -1L
    private var vlcLastRawProbeMs: Long = -1L
    // rawKBps=1286 (512 كيلوبايت وصلت خلال 398ms فقط) يثبت إن خط الإنترنت/
    // السيرفر سريع، مش هو سبب الـbufferMs (كان 2728ms بنفس اللحظة). يعني
    // التأخير فعليًا داخل جهاز التلفزيون نفسه (مش الشبكة) — إما بمرحلة تحليل
    // الملف قبل ما يجهز مخرج الفيديو، أو بمرحلة تهيئة فك التشفير (decoder)
    // بعد ما يجهز. حدث Vout من libVLC (جاهزية مخرج الفيديو/الـdecoder) بيفصل
    // هاد الوقت لجزءين حقيقيين بدل ما نخمن.
    private var vlcFirstVoutAtMs: Long = 0L
    private var vlcLastPreVoutMs: Long = -1L
    private var vlcLastPostVoutMs: Long = -1L

    private fun runRawHttpProbe(url: String) {
        Thread {
            try {
                val t0 = System.currentTimeMillis()
                val conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.setRequestProperty("Range", "bytes=0-524287") // أول 512 كيلوبايت فقط
                conn.connect()
                val stream = conn.inputStream
                val buf = ByteArray(8192)
                var total = 0L
                var n: Int
                while (true) {
                    n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total >= 524288L) break
                }
                try { stream.close() } catch (ignored: Throwable) { }
                try { conn.disconnect() } catch (ignored: Throwable) { }
                val t1 = System.currentTimeMillis()
                val ms = (t1 - t0).coerceAtLeast(1L)
                vlcLastRawProbeBytes = total
                vlcLastRawProbeMs = ms
                vlcLastRawProbeKBps = (total / 1024.0f) / (ms / 1000.0f)
            } catch (ignored: Throwable) { }
        }.start()
    }

    private fun startVlcStatsPoll() {
        stopVlcStatsPoll()
        vlcReadTrace.clear()
        val r = object : Runnable {
            override fun run() {
                try {
                    val st = vlcPlayer?.media?.getStats()
                    if (st != null) vlcReadTrace.add(st.demuxReadBytes.toLong() / 1024L)
                } catch (ignored: Throwable) { }
                if (vlcReadTrace.size < 24) { // سقف ~12 ثانية حتى لو علق التشغيل
                    posTickHandler.postDelayed(this, 500)
                }
            }
        }
        vlcStatsPollRunnable = r
        posTickHandler.postDelayed(r, 500)
    }
    private fun stopVlcStatsPoll() {
        vlcStatsPollRunnable?.let { posTickHandler.removeCallbacks(it) }
        vlcStatsPollRunnable = null
    }
    private lateinit var vlcVideoLayout: VLCVideoLayout
    // ستارة سودة بسيطة فوق طبقة فيديو VLC — تظهر لحظة بدء أي تشغيل جديد
    // لتغطية آخر كادر من الفيلم السابق (راجع تعليق resetVlcEngine)، وتختفي
    // بس لما أول كادر حقيقي من الفيلم الجديد يوصل فعلًا (حدث Playing).
    private lateinit var vlcCurtain: View
    private var vlcPosTickRunnable: Runnable? = null

    // نحدّث JS كل ثانية وقت التشغيل الفعلي فقط (مش بس عند كل حدث state من
    // ExoPlayer) — من دونها شريط الوقت/التقدّم يضل "مجمّد" على آخر رقم وصل
    // بحدث سابق لحد ما يصير حدث جديد (إيقاف مؤقت، Seek...)، حتى لو الفيديو
    // فعليًا شغّال وبيتحرك — هاد بالضبط اللي لاحظناه بفيديو حقيقي من المستخدم:
    // الوقت واقف على 0:00 رغم ظهور المدة الكاملة (يعني ExoPlayer وصل فعليًا
    // لحالة جاهزة ومعروفة المدة، بس ما في تحديث دوري يعكس تقدّم التشغيل).
    // كانت كل 500ms أصلًا، بس تقرير حقيقي من جهاز المستخدم (صندوق TV ضعيف)
    // لاحظ إنه التطبيق صار "ثقيل" وقت التشغيل — كل تكة كانت تستدعي
    // evaluateJavascript عبر الـWebView bridge بمعدّل مرتين بالثانية بنفس
    // وقت فك تشفير فيديو حقيقي، فخفّفناها لثانية وحدة (كافية جدًا لدقة شريط
    // تقدّم/وقت عرض، مش محتاجين نص ثانية إطلاقًا)، مع تحديث خفيف بالـJS
    // لعنصرين بس بدل إعادة بناء الشاشة كاملة كل تكة (راجع updatePlayerProgress
    // بـindex.html).
    private val posTickHandler = Handler(Looper.getMainLooper())
    private var posTickRunnable: Runnable? = null
    private fun startPosTicker() {
        stopPosTicker()
        val r = object : Runnable {
            override fun run() {
                notifyPlayerState("playing", null)
                posTickHandler.postDelayed(this, 1000)
            }
        }
        posTickRunnable = r
        posTickHandler.postDelayed(r, 1000)
    }
    private fun stopPosTicker() {
        posTickRunnable?.let { posTickHandler.removeCallbacks(it) }
        posTickRunnable = null
    }

    // بلاغ حقيقي من المستخدم: بدّل من قناة لقناة وطلع اسم القناة الجديدة
    // صحيح فوق الشاشة، بس الصوت/الصورة ضلّوا من القناة القديمة بالضبط —
    // يعني ExoPlayer نفسه ما كان عم يبدّل البث الفعلي رغم استدعاء
    // setMediaItem بنفس الـinstance القديم (نفس درس VLC بالضبط فوق: إعادة
    // استخدام نفس المشغّل بين التشغيلات غير موثوقة). الحل: نفس الطريقة
    // المُجرَّبة لـVLC — فك وتحرير المشغّل القديم بالكامل وبناء وحدة جديدة
    // كل مرة بدل إعادة استخدامه، بدل الاعتماد على stop()+clearMediaItems()
    // وحدهم.
    private fun resetExoEngine() {
        try {
            exo?.let { old ->
                old.stop()
                old.clearMediaItems()
                old.release()
            }
        } catch (ignored: Throwable) { }
        exo = null
    }
    private fun ensurePlayer(): ExoPlayer {
        exo?.let { return it }
        // setEnableDecoderFallback(true): لو فشل الـhardware decoder الافتراضي
        // بفك تشفير H.264/HEVC على جهاز معيّن (شائع ببعض صناديق IPTV/أجهزة
        // Android TV الرخيصة)، ExoPlayer يرجع تلقائيًا لمحاولة decoder بديل
        // (software) بدل ما يفشل التشغيل كليًا بصمت أو برسالة خطأ غير واضحة.
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        // مهم جدًا: سيرفرات Xtream الحقيقية غالبًا وراها Cloudflare أو بروكسي
        // عكسي بيفرض تحويل http->https (نفس بالضبط الملاحظة الموجودة بتعليق
        // fetchRawStream بـCatalogImport.kt لطلبات الـAPI). بس هونيك كنا نلاحقه
        // يدويًا بكود أندرويد أصلي؛ لرابط الفيديو نفسه كنا نسلّمه مباشرة
        // لـExoPlayer بإعدادات الشبكة الافتراضية، واللي بالـDefault ما بتتابع
        // أي تحويل بين http و https (allowCrossProtocolRedirects=false)،
        // فالطلب يفشل بصمت أو يعلّق بلا نهاية. هاد سبب حقيقي محتمل جدًا
        // لعلّة "صوت+صورة وما في شي عم يصير" اللي وصلت من جهاز حقيقي.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Mozilla/5.0 (Linux; Android) ORBITTV")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(15000)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(dataSourceFactory)
        // مهم جدًا (سبب حقيقي موثّق لعلّة "الصورة شغالة والصوت غايب" بـExoPlayer/
        // Media3): البناء الافتراضي لـExoPlayer.Builder ما بيطلب تركيز الصوت
        // (Audio Focus) تلقائيًا من النظام إلا لو مررنا handleAudioFocus=true
        // صراحة. على بعض أجهزة TV Box، من دون طلب تركيز صوت رسمي، خدمة الصوت
        // بالنظام ممكن ما توجّه الصوت للخرج إطلاقًا رغم إن الفيديو عم يتفك
        // تشفيره ويتعرض طبيعي (رندرر الصورة والصوت مستقلّين عن بعض بـExoPlayer،
        // فهالفشل بيصير بصمت بدون ما يوقف التشغيل أو يرمي خطأ).
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        // سبب حقيقي ثاني موثّق لنفس العرض: محتوى صوت متعدد القنوات (5.1/7.1 —
        // شائع جدًا بترميز EAC3/AC3 بسيرفرات Xtream) ممكن يفشل فك تشفيره
        // للخرج الفعلي لو عدد قنوات الصوت أكبر مما يدعمه خرج الجهاز، حتى لو
        // الـvideo codec نفسه (eac3) كان سبق واشتغل بملف ثاني بعدد قنوات
        // مختلف. هاد القيد يخلي اختيار مسار الصوت يتأقلم مع إمكانيات الجهاز
        // الفعلية بدل ما يفشل بصمت. (الدالة موجودة فقط على
        // DefaultTrackSelector.Parameters.Builder، مش على TrackSelectionParameters
        // الأساسية العامة — لهيك لازم DefaultTrackSelector صريح هون.)
        val trackSelector = DefaultTrackSelector(this)
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setConstrainAudioChannelCountToDeviceCapabilities(true)
            .build()
        // بلاغ حقيقي من المستخدم: تأخير محسوس بفتح القناة (نفس درس تأخير
        // بداية الأفلام بـVLC). الإعداد الافتراضي لـExoPlayer (DefaultLoadControl)
        // بينتظر يجمّع حوالي 2.5 ثانية من البيانات قبل ما يطلع من حالة
        // "Buffering" أول مرة — مناسب لفيديو عند الطلب بس زيادة عن اللزوم
        // لبث مباشر (IPTV) وقت الفتح الأول. نخفّف "bufferForPlaybackMs" بس
        // (أول تشغيل)، ونخلّي "bufferForPlaybackAfterRebufferMs" أعلى شوي
        // (لو صار تقطّع لاحقًا أثناء المشاهدة، نرجع نجمّع كمية أوفر قبل ما
        // نكمّل تشغيل، عشان ما يصير تقطيع متكرر كل ثانيتين على نت متذبذب).
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                500,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .build()
        val p = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
            .build()
        playerView.player = p
        // بلاغ حقيقي من المستخدم: أول قناة لايف يفتحها بعد ما يفتح التطبيق
        // بتطلع صورة بس بدون تشغيل فعلي (لازم يضغط OK يدويًا حتى تمشي)، وبعد
        // هيك كل القنوات التالية تشتغل عادي من أول فتح بدون أي تدخّل. هاد
        // نمط معروف بـExoPlayer/Media3 مع handleAudioFocus=true فوق: طلب
        // تركيز الصوت (Audio Focus) أول تشغيل بعد فتح التطبيق مباشرة ممكن
        // يُرفض لحظيًا من نظام أندرويد (خدمة الصوت لسا ما خلصت تجهّز)، فـ
        // Media3 بيوقف playWhenReady تلقائيًا بصمت (الصورة تفك تشفيرها
        // وتظهر عادي، بس التشغيل الفعلي متوقف) — بالضبط نفس اللي بيصلحه
        // ضغط OK يدويًا (resumePlayback تحت بيعيد playWhenReady=true، وبهاي
        // المرة الخدمة جاهزة فيوافق). منعالجها آليًا هون: لو السبب تحديدًا
        // فقدان/رفض تركيز الصوت، نعيد المحاولة مرة وحدة تلقائيًا بعد تأخير
        // بسيط بدل ما ننتظر المستخدم يتدخّل يدويًا.
        var focusRetried = false
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val s = when (state) {
                    Player.STATE_BUFFERING -> "buffering"
                    Player.STATE_READY -> if (p.playWhenReady) "playing" else "paused"
                    Player.STATE_ENDED -> "ended"
                    else -> "idle"
                }
                if (s != "playing") stopPosTicker()
                notifyPlayerState(s, null)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) { startPosTicker(); notifyPlayerState("playing", null) }
                else stopPosTicker()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady &&
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS &&
                    !focusRetried
                ) {
                    focusRetried = true
                    posTickHandler.postDelayed({
                        try { if (exo === p) p.playWhenReady = true } catch (ignored: Throwable) { }
                    }, 400)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                stopPosTicker()
                notifyPlayerState("error", error.message ?: "Playback error")
            }
            // تشخيص حقيقي ضروري: بعد عدة محاولات إصلاح "فشلت" على جهاز المستخدم
            // الحقيقي (وتجربة PixelFormat.TRANSLUCENT اللي زادت الوضع سوء بدل
            // ما تصلحه)، صار واضح إنه التخمين الأعمى مكلف جدًا (كل جولة تحتاج
            // بناء + نسخة + تجربة على جهاز حقيقي ما عندي وصول مباشر له). هاد
            // الحدث يخبرنا بالضبط: هل الفيديو أصلًا انفك تشفيره لأبعاد حقيقية
            // (يعني المشكلة بالعرض/التركيب فقط) أو لا (يعني المشكلة بفك
            // التشفير/اختيار المسار نفسه) — نعرض هاد كنص تشخيصي صغير دائم
            // الظهور بشاشة التشغيل (راجع renderDiagLine بـindex.html) حتى لو
            // الفيديو نفسه أسود تمامًا، عشان أي تجربة جاية تعطينا حقائق مش تخمين.
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                notifyPlayerState(null, null)
            }
        })
        exo = p
        return p
    }

    private fun buildDiagString(): String {
        return try {
            val p = exo
            val surfaceClass = playerView.videoSurfaceView?.javaClass?.simpleName ?: "none"
            val vs = p?.videoSize
            val vw = vs?.width ?: 0
            val vh = vs?.height ?: 0
            val vcodec = p?.videoFormat?.sampleMimeType ?: "-"
            val acodec = p?.audioFormat?.sampleMimeType ?: "-"
            val pw = p?.playWhenReady ?: false
            // بلاغ حقيقي من المستخدم: الفيديو اشتغل بس لسا "بحجم صغير" حتى بعد
            // إصلاح setLivePreviewRectFrac (نسب بدل devicePixelRatio). نحتاج
            // نعرف بالضبط الأرقام الحقيقية (أبعاد root، والمستطيل المحسوب
            // فعليًا لـplayerView) من جهاز المستخدم بدل ما نخمّن من صورة —
            // lastPreviewRectDebug بيتحدّث بالضبط وقت setLivePreviewRectFrac.
            "surface=$surfaceClass video=${vw}x${vh} vcodec=$vcodec acodec=$acodec playWhenReady=$pw" +
                (if (lastPreviewRectDebug.isNotEmpty()) " | $lastPreviewRectDebug" else "")
        } catch (e: Exception) { "diag error: " + (e.message ?: "") }
    }
    private var lastPreviewRectDebug: String = ""

    // ---------------- محرك VLC المدمج (أفلام/مسلسلات) ----------------
    private fun ensureVlcPlayer(): VlcMediaPlayer {
        vlcPlayer?.let { return it }
        val mp = VlcMediaPlayer(libVlc)
        mp.attachViews(vlcVideoLayout, null, false, false)
        mp.setEventListener { event ->
            when (event.type) {
                VlcMediaPlayer.Event.Playing -> {
                    if (vlcPlaybackStartedAtMs > 0L) {
                        val now = System.currentTimeMillis()
                        vlcLastStartupMs = now - vlcPlaybackStartedAtMs
                        if (vlcFirstBufferingAtMs > 0L) {
                            vlcLastConnectMs = vlcFirstBufferingAtMs - vlcPlaybackStartedAtMs
                            vlcLastBufferMs = now - vlcFirstBufferingAtMs
                        }
                        vlcPlaybackStartedAtMs = 0L // ما نحسب أي Playing تاني (Resume بعد Pause) كأنه بداية جديدة
                        vlcFirstBufferingAtMs = 0L
                        if (vlcFirstVoutAtMs > 0L) {
                            vlcLastPostVoutMs = now - vlcFirstVoutAtMs
                        }
                        vlcFirstVoutAtMs = 0L
                        try {
                            val statsObj = mp.media?.getStats()
                            if (statsObj != null) {
                                vlcLastInputKbps = statsObj.inputBitrate
                                vlcLastDemuxKbps = statsObj.demuxBitrate
                                vlcLastReadKB = (statsObj.demuxReadBytes.toLong()) / 1024L
                            }
                        } catch (ignored: Throwable) { }
                    }
                    stopVlcStatsPoll()
                    startVlcPosTicker(); notifyVlcPlayerState("playing", null)
                    runOnUiThread { try { vlcCurtain.visibility = View.GONE } catch (ignored: Throwable) { } }
                }
                VlcMediaPlayer.Event.Paused -> { stopVlcPosTicker(); notifyVlcPlayerState("paused", null) }
                VlcMediaPlayer.Event.Buffering -> {
                    if (vlcFirstBufferingAtMs == 0L && vlcPlaybackStartedAtMs > 0L) {
                        vlcFirstBufferingAtMs = System.currentTimeMillis()
                    }
                    notifyVlcPlayerState("buffering", null)
                }
                VlcMediaPlayer.Event.Vout -> {
                    if (vlcFirstVoutAtMs == 0L && vlcPlaybackStartedAtMs > 0L) {
                        val now = System.currentTimeMillis()
                        vlcFirstVoutAtMs = now
                        vlcLastPreVoutMs = now - vlcPlaybackStartedAtMs
                    }
                }
                VlcMediaPlayer.Event.Stopped -> { stopVlcStatsPoll(); stopVlcPosTicker(); notifyVlcPlayerState("idle", null) }
                VlcMediaPlayer.Event.EndReached -> { stopVlcStatsPoll(); stopVlcPosTicker(); notifyVlcPlayerState("ended", null) }
                VlcMediaPlayer.Event.EncounteredError -> {
                    stopVlcStatsPoll(); stopVlcPosTicker(); notifyVlcPlayerState("error", "VLC playback error")
                    runOnUiThread { try { vlcCurtain.visibility = View.GONE } catch (ignored: Throwable) { } }
                }
                else -> {}
            }
        }
        vlcPlayer = mp
        return mp
    }

    // بلاغ حقيقي من المستخدم: كادر آخر فيلم كان شغال بيظهر لحظة فتح فيلم
    // جديد (قبل ما الفيديو الجديد يبدأ يرسم). نفس بالضبط علّة ExoPlayer
    // القديمة اللي انحلّت بـsetKeepContentOnPlayerReset(false) — بس
    // VLCVideoLayout ما عنده خيار مكافئ. **محاولة أولى** (بناء
    // VLCVideoLayout جديد بالكامل لكل تشغيل) سبّبت تراجع حقيقي اكتشفه
    // المستخدم فورًا: الصوت ظل شغال بس الصورة صارت سودة بالكامل — على
    // الأغلب لأنه attachViews() اتصل على الطبقة الجديدة قبل ما ياخذ نظام
    // أندرويد فرصة يقيسها/يرتّبها (layout pass)، فسطح الفيديو الأصلي
    // (Surface) ما اتربط صح. **الحل**: نخلي نفس VLCVideoLayout الوحيدة
    // (المبنية مرة وحدة بـonCreate، بالضبط متل الإصدار يلي كان شغال صوت
    // وصورة مع بعض) — وبدل ما نلمس السطح نفسه، نغطيه بستارة سودة بسيطة
    // (vlcCurtain) لحظة بدء أي تشغيل جديد، ونشيلها بس لما أول كادر حقيقي
    // يوصل فعلًا (حدث Playing من VLC).
    //
    // **محاولة ثانية فشلت كمان** (بالبناء #56 إلى #59): استدعاء stop() على
    // نفس كائن VlcMediaPlayer القديم وإعادة استخدامه لتشغيل جديد (media
    // جديد + play() على نفس الكائن). المستخدم وثّق بفيديو حقيقي نفس علّة
    // "عالق على Buffering للأبد + صوت وصورة غايبين + الجهاز نفسه يتجمد"
    // حتى بعد ما شلنا تلميح الديمكسر بالكامل (يعني هو مش السبب الحقيقي
    // متل ما ظنيت — كان موجود بالبناء #55 يلي اشتغل جزئيًا فيه الصوت).
    // الفرق الفعلي الوحيد بين #55 (صوت اشتغل) و#56+ (تجمّد كامل) هو هاد
    // الاستبدال بالذات: #55 كانت تبني MediaPlayer جديد بالكامل لكل تشغيل
    // (مع طبقة عرض جديدة أيضًا)، و#56+ صارت تعيد استخدام نفس الكائن بعد
    // stop(). على الأغلب في علّة حقيقية بمكتبة libVLC نفسها لما نعيد
    // استخدام نفس MediaPlayer بسرعة بعد إيقافه (race/حالة داخلية ما
    // اتنضّفت كفاية). الحل الآمن: نحرر الكائن القديم بالكامل (stop +
    // detachViews + release) ونبني كائن MediaPlayer جديد تمامًا لكل
    // تشغيل — بس على نفس طبقة العرض الموجودة أصلًا (مش طبقة جديدة)، فنتجنب
    // علّة #55 (الطبقة الجديدة غير المرتّبة) وعلّة #56+ (إعادة استخدام نفس
    // الكائن) مع بعض.
    private fun resetVlcEngine() {
        // ملاحظة: بدون bringToFront() عمدًا — ترتيب الطبقات ثابت من onCreate
        // (vlcCurtain فوق vlcVideoLayout وتحت web دائمًا)، وbringToFront()
        // كانت رح تحط الستارة فوق web نفسها فتغطي حتى نص "Buffering"/التحكم.
        try { vlcCurtain.visibility = View.VISIBLE } catch (ignored: Throwable) { }
        // لو كانت آخر شاشة مفتوحة قناة مباشرة، startPlayback فوق بيخفي هاد
        // الـview كليًا (GONE) حتى ما يغطي فيديو اللايف بآخر كادر فيلم قديم.
        // لازم نرجعه ظاهر هون قبل أي تشغيل فيلم/مسلسل جديد، وإلا الفيلم
        // الجديد نفسه رح يضل مخفي وراء الستارة/الـWebView بدون أي سبب واضح.
        try { vlcVideoLayout.visibility = View.VISIBLE } catch (ignored: Throwable) { }
        stopVlcStatsPoll()
        try {
            vlcPlayer?.let { old ->
                old.stop()
                old.detachViews()
                old.release()
            }
        } catch (ignored: Throwable) { }
        vlcPlayer = null
    }

    private fun startVlcPosTicker() {
        stopVlcPosTicker()
        val r = object : Runnable {
            override fun run() {
                notifyVlcPlayerState("playing", null)
                posTickHandler.postDelayed(this, 1000)
            }
        }
        vlcPosTickRunnable = r
        posTickHandler.postDelayed(r, 1000)
    }
    private fun stopVlcPosTicker() {
        vlcPosTickRunnable?.let { posTickHandler.removeCallbacks(it) }
        vlcPosTickRunnable = null
    }

    private fun buildVlcDiagString(): String {
        return try {
            val mp = vlcPlayer
            val vt = mp?.vlcVout?.areViewsAttached() ?: false
            val startupPart = if (vlcLastStartupMs >= 0) " startupMs=$vlcLastStartupMs" else ""
            val splitPart = if (vlcLastConnectMs >= 0 && vlcLastBufferMs >= 0) " connectMs=$vlcLastConnectMs bufferMs=$vlcLastBufferMs" else ""
            val statsPart = if (vlcLastInputKbps >= 0f) " inputKbps=${vlcLastInputKbps.toInt()} demuxKbps=${vlcLastDemuxKbps.toInt()} readKB=$vlcLastReadKB" else ""
            val tracePart = if (vlcReadTrace.isNotEmpty()) " trace500ms=" + vlcReadTrace.joinToString(",") else ""
            val rawPart = if (vlcLastRawProbeKBps >= 0f) " rawKBps=${vlcLastRawProbeKBps.toInt()} rawBytes=$vlcLastRawProbeBytes rawMs=$vlcLastRawProbeMs" else ""
            val voutPart = if (vlcLastPreVoutMs >= 0 && vlcLastPostVoutMs >= 0) " preVoutMs=$vlcLastPreVoutMs postVoutMs=$vlcLastPostVoutMs" else ""
            "engine=vlc attached=$vt playing=${mp?.isPlaying ?: false}$startupPart$splitPart$statsPart$tracePart$rawPart$voutPart"
        } catch (e: Exception) { "vlc diag error: " + (e.message ?: "") }
    }

    private fun notifyVlcPlayerState(state: String?, errorMsg: String?) {
        runOnUiThread {
            try {
                val stateJs = if (state == null) "null" else org.json.JSONObject.quote(state)
                val errJs = if (errorMsg == null) "null" else org.json.JSONObject.quote(errorMsg)
                val mp = vlcPlayer
                val posMs = mp?.time ?: 0L
                val durMs = mp?.length?.takeIf { it > 0 } ?: 0L
                val diag = buildVlcDiagString()
                web.evaluateJavascript(
                    "(function(){ if(window.onPlayerState) window.onPlayerState(" +
                        stateJs + "," + errJs + "," + posMs + "," + durMs + "," + org.json.JSONObject.quote(diag) + "); })();",
                    null
                )
            } catch (ignored: Throwable) { }
        }
    }

    // state=null معناها "حدّث التشخيص بس، بدون تغيير حالة التشغيل المعروضة
    // بالواجهة" (مستخدم من onVideoSizeChanged اللي ممكن يتصل بأي وقت بدون
    // تغيّر حقيقي بـstate التشغيل نفسه)
    private fun notifyPlayerState(state: String?, errorMsg: String?) {
        runOnUiThread {
            try {
                val stateJs = if (state == null) "null" else org.json.JSONObject.quote(state)
                val errJs = if (errorMsg == null) "null" else org.json.JSONObject.quote(errorMsg)
                val posMs = exo?.currentPosition ?: 0L
                val durMs = exo?.duration?.takeIf { it > 0 } ?: 0L
                val diag = buildDiagString()
                web.evaluateJavascript(
                    "(function(){ if(window.onPlayerState) window.onPlayerState(" +
                        stateJs + "," + errJs + "," + posMs + "," + durMs + "," + org.json.JSONObject.quote(diag) + "); })();",
                    null
                )
            } catch (ignored: Throwable) { }
        }
    }

    // حد أقصى عملي لحجم كاش WebView (صور + طلبات شبكة) على القرص — افتراضي
    // 250MB (منتصف المدى 150-300MB المقترح). أندرويد الحديث ما بوفّر API رسمي
    // لتحديد سقف كاش WebView الداخلي (Chromium) مباشرة، ولا لحذف أقدم عنصر
    // فيه لحاله بأمان (بنية فهرسة داخلية معقدة لو لمسناها يدويًا ممكن تتلف)،
    // فالحل العملي الآمن المطبّق هون: نقيس حجم مجلد الكاش عند كل إقلاع
    // للتطبيق، ولو تجاوز السقف نعمل تفريغ كامل (WebView.clearCache) بدل ما
    // يضل يكبر بلا حدود. هاد قيد منصة حقيقي (Android/WebView)، مش تصميم بديل
    // — تحكّم أدق (حذف الأقدم فقط تدريجيًا) بيحتاج محمّل صور خاص نتحكم فيه
    // بالكامل (خارج نطاق هاي الخطوة التي تعتمد على كاش WebView المدمج).
    private fun enforceWebViewCacheLimit(maxBytes: Long = 250L * 1024 * 1024) {
        try {
            if (dirSize(cacheDir) > maxBytes) web.clearCache(true)
        } catch (ignored: Exception) { }
    }
    private fun dirSize(f: java.io.File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        var total = 0L
        f.listFiles()?.forEach { total += dirSize(it) }
        return total
    }
    // طلب صريح من المستخدم (2026-12-12): "تنظيف التطبيق من ملفات زايدة" على
    // جهاز العميل. ملف تحديث APK المنزّل (cacheDir/updates/update.apk) ما
    // منقدر نحذفه فورًا بعد startActivity(installIntent) -- شاشة التثبيت
    // (PackageInstaller) بتقرأه بشكل غير متزامن عبر FileProvider، فحذفه
    // بهاللحظة ممكن يفشّل التثبيت. الحل الآمن: نحذفه بأول إقلاع تالي
    // للتطبيق (سواء نجح التثبيت -- صار عندنا نسخة جديدة فعليًا -- أو
    // انلغى -- مفيش داعي نحتفظ فيه، فحص التحديثات بيعيد تنزيله لو لسا محتاج).
    private fun cleanupStaleUpdateApk() {
        try {
            val f = File(File(cacheDir, "updates"), "update.apk")
            if (f.exists()) f.delete()
        } catch (ignored: Exception) { }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cleanupStaleUpdateApk()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // تم تجربة window.setFormat(PixelFormat.TRANSLUCENT) هون (نظريًا
        // الحل القياسي لتركيب شفافية بمستوى النافذة)، بس على جهاز المستخدم
        // الحقيقي سبّبت تراجع كامل: فقدان الصوت *كمان* (كان شغال قبلها)، مش
        // بس الصورة. يعني على هالفئة من أجهزة TV Box، فرض PixelFormat
        // TRANSLUCENT على كامل نافذة النشاط بيكسر مسار تركيب الفيديو/الصوت
        // تمامًا بدل ما يصلحه (غالبًا الجهاز ما بيقدر يخصص "طبقة عرض" (overlay
        // plane) صحيحة لما تصير النافذة كلها شفافة). تراجعنا عنها عمدًا —
        // راجع تعليقات enterFullscreenPlayback/body.player-active بـindex.html
        // للإصلاح الفعلي (الشفافية عبر CSS فقط، بدون لمس تهيئة النافذة).

        web = WebView(this)
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        // شفاف صراحة: لما الفيديو يشتغل، الـHTML (شريط التحكم/دليل البرامج)
        // لازم يقعد كطبقة شفافة فوق الفيديو الحقيقي تحته، مش يغطّيه بخلفية
        // سوليدة. الصفحة نفسها (body) عندها خلفية سوليدة بكل الشاشات العادية،
        // وبتصير شفافة جزئيًا بس بشاشة التشغيل (راجع #liveoverlay بـindex.html)
        web.setBackgroundColor(Color.TRANSPARENT)

        // لازم نبنيه من XML (res/layout/player_view.xml) مش PlayerView(this)
        // المباشر، عشان نقدر نحدد app:surface_type="texture_view" — راجع
        // التعليق المفصّل بذلك الملف لسبب هالقرار (علّة "صوت بدون صورة"
        // الحقيقية المكتشفة من جهاز المستخدم).
        playerView = LayoutInflater.from(this).inflate(R.layout.player_view, null) as PlayerView
        playerView.useController = false // التحكم كله من واجهتنا بالـD-pad، مش شريط ExoPlayer الجاهز
        // false (كانت true): منع ظهور آخر كادر من الفيديو/الفيلم السابق لحظة
        // الانتقال لفيلم جديد — بلاغ حقيقي من المستخدم. راجع التعليق المفصّل
        // بـres/layout/player_view.xml (المصدر الفعلي لهالقيمة؛ هاد استدعاء
        // برمجي إضافي بس للتوضيح/الاتساق مع نفس القيمة).
        playerView.setKeepContentOnPlayerReset(false)

        // طبقة عرض محرك VLC المدمج (أفلام/مسلسلات فقط — المرحلة الأولى).
        // نفس ترتيب الطبقات تمامًا متل playerView: تحت web (HTML) اللي
        // بيضل شفاف فوقها وقت التشغيل. العرض الفعلي (ExoPlayer أو VLC) يتقرر
        // وقت التشغيل حسب أي محرك طلبناه من JS (startPlayback العادي يستخدم
        // playerView/ExoPlayer للبث المباشر، startPlaybackVlc يستخدم هاي
        // الطبقة للأفلام/المسلسلات)، فما في تعارض ظهور بين الاثنين.
        vlcVideoLayout = VLCVideoLayout(this)
        // الستارة السودة (راجع تعليق تعريف vlcCurtain فوق) — تقعد فوق
        // vlcVideoLayout مباشرة بترتيب الطبقات، وتحت web (يلي بيضل هو
        // الطبقة الأعلى دائمًا لعناصر التحكم/الحالة بالواجهة).
        vlcCurtain = View(this)
        vlcCurtain.setBackgroundColor(Color.BLACK)
        vlcCurtain.visibility = View.GONE

        root = FrameLayout(this)
        root.addView(playerView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(vlcVideoLayout, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(vlcCurtain, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        hideBars()
        enforceWebViewCacheLimit()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowUniversalAccessFromFileURLs = true
            allowFileAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // بلاغ حقيقي من المستخدم: بعد كل تحديث، أول ما يفتح التطبيق
            // بيبيّن تصميم الواجهة *القديم* (قبل التحديث) لثانية قبل ما
            // يرجع يتحدّث للتصميم الجديد. السبب: LOAD_DEFAULT بيخلي WebView
            // يحتفظ بنسخة مخزّنة (disk cache) لصفحة index.html نفسها حسب
            // رابطها (file:///android_asset/index.html) من قبل التحديث،
            // ويعرضها أول شي لحد ما يتأكد إنها قديمة ويعيد التحميل -- هاد
            // بالضبط الوميض يلي وصفه. بما إنه الصفحة محمّلة من ملفات
            // التطبيق المحلية أصلًا (سريعة فورًا، ما إلها أي فايدة حقيقية من
            // الكاش)، LOAD_NO_CACHE يمنع هالتخزين نهائيًا ويضمن إنه كل فتح
            // للتطبيق (خصوصًا بعد تحديث) يعرض آخر نسخة فعلية من أول لحظة.
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        web.webViewClient = object : WebViewClient() {
            // بروكسي داخلي لطلبات Xtream API: صفحة الويب (file://) ما بتقدر تعمل
            // fetch مباشر لسيرفر Xtream الحقيقي وتقرأ الرد — أغلب سيرفرات Xtream
            // ما بترجع ترويسات CORS، فالمتصفح يرفض قراءة الرد حتى لو نجح الاتصال
            // فعليًا. هون نعترض أي طلب لمضيف وهمي "proxy.local" ونسوي الاتصال
            // الحقيقي بكود أندرويد أصلي (ما إله علاقة بمفهوم CORS إطلاقًا)،
            // ونرجّع الرد مع ترويسة Access-Control-Allow-Origin مسموحة.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.host != "proxy.local") return null
                val cors = mapOf("Access-Control-Allow-Origin" to "*")
                return try {
                    var target = u.getQueryParameter("u") ?: return null
                    // HttpURLConnection ما بتتابع التحويل (redirect) تلقائيًا لو
                    // غيّر البروتوكول (http<->https) — شائع جدًا بسيرفرات Xtream
                    // الحقيقية اللي وراها Cloudflare أو بروكسي عكسي بيفرض https،
                    // فنتابعه يدويًا هون.
                    //
                    // علّة حقيقية انصلحت هون: كل مهلة (connectTimeout/readTimeout)
                    // كانت تنطبق لكل "قفزة" تحويل (redirect) لحالها — يعني لو
                    // السيرفر عمل مثلاً 3 تحويلات وكل وحدة بطيئة/عالقة، الوقت
                    // الكلي قبل ما ترجع أي استجابة (حتى لو خطأ) كان يقدر يوصل
                    // لدقائق، وهيك كانت تظهر شاشة تسجيل الدخول عالقة ع"Connecting…"
                    // لوقت طويل جدًا رغم إنها كانت رح ترجع خطأ أخيرًا. هلأ نحط
                    // مهلة إجمالية (overallDeadlineMs) على كامل حلقة التحويلات،
                    // فإذا تجاوزناها منرجع 504 فورًا بدل ما نكمل نجرب قفزات جديدة.
                    val startMs = System.currentTimeMillis()
                    val overallDeadlineMs = 10000L
                    var c: HttpURLConnection? = null
                    var redirects = 0
                    var timedOut = false
                    while (true) {
                        if (System.currentTimeMillis() - startMs > overallDeadlineMs) { timedOut = true; break }
                        val cc = URL(target).openConnection() as HttpURLConnection
                        c = cc
                        cc.connectTimeout = 4000
                        cc.readTimeout = 6000
                        cc.instanceFollowRedirects = false
                        cc.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ORBITTV")
                        val code = cc.responseCode
                        if (code in 300..399 && redirects < 6) {
                            val loc = cc.getHeaderField("Location")
                            if (loc.isNullOrEmpty()) break
                            target = if (loc.startsWith("http://") || loc.startsWith("https://")) loc
                                      else URL(URL(target), loc).toString()
                            redirects++
                            continue
                        }
                        break
                    }
                    if (timedOut || c == null) {
                        return WebResourceResponse(
                            "application/json", "utf-8", 504, "Gateway Timeout", cors,
                            ByteArrayInputStream("server took too long to respond".toByteArray())
                        )
                    }
                    val finalConn = c
                    val code = finalConn.responseCode
                    val stream = (if (code >= 400) finalConn.errorStream else finalConn.inputStream)
                        ?: ByteArrayInputStream(ByteArray(0))
                    WebResourceResponse(
                        "application/json", "utf-8", code,
                        if (code in 200..299) "OK" else "Error", cors, stream
                    )
                } catch (e: Exception) {
                    WebResourceResponse(
                        "application/json", "utf-8", 502, "Bad Gateway", cors,
                        ByteArrayInputStream((e.message ?: "error").toByteArray())
                    )
                }
            }

            // طلب صريح من المستخدم: تريلر يوتيوب المُضمّن (iframe) ببانر الهوم
            // لازم يشتغل جوا التطبيق نفسه -- بلّغ "لسا مشاهدة على يوتيوب" بعد
            // بناء سابق، يعني صفحة يوتيوب المُضمّنة كانت فعليًا "تهرب" من
            // الـWebView لتطبيق يوتيوب الخارجي (سلوك معروف لبعض نسخ WebView
            // على صناديق أندرويد TV الرخيصة: لما السياق المُضمّن يفشل بتشغيل
            // الفيديو -- مثلًا بسبب origin غير https حقيقي لأن صفحتنا محمّلة
            // من file:// -- جافاسكربت يوتيوب نفسها بتعمل تنقّل كامل (ليس جوا
            // الـiframe بس) لرابط يوتيوب أو intent:// يفتح تطبيق يوتيوب).
            // هلأ نمنع صراحة أي تنقّل بالـWebView الرئيسي بره صفحتنا المحلية،
            // حتى لو حاول يوتيوب يهرب منها ما بينجح ويضل التطبيق واقف مكانه
            // (أسوأ حالة: الفيديو ما بيشتغل ويضل على صورة الخلفية العادية،
            // مش يفتح تطبيق يوتيوب فجأة فوق التطبيق).
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return request.url.scheme != "file"
            }
            // فيديو حقيقي من المستخدم بعد بناء سابق أضاف الـoverride فوق: التطبيق
            // الحقيقي ليوتيوب انفتح برضو ("There was a player configuration
            // error" -- رسالة خطأ تطبيق يوتيوب نفسه ظاهرة فوق شاشة سودا، مش
            // واجهة تطبيقنا). السبب الأرجح: صندوق IPTV هاد بيشغّل نسخة WebView
            // قديمة بتستخدم الـoverload المهجور (deprecated) الآخذ String بدل
            // WebResourceRequest -- النظام بيستدعي الوحدة يلي يدعمها هو بس،
            // فلو بس عندنا الوحدة الجديدة (API 24+) وجهازه بيستخدم القديمة،
            // override فوق ما كان ينفّذ إطلاقًا. هلأ نضيف نفس المنطق بالوحدتين
            // الاثنتين، يغطّي كل نسخ أندرويد/WebView.
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                return !url.startsWith("file:")
            }
        }
        // حماية إضافية: لو صفحة يوتيوب المُضمّنة حاولت تفتح نافذة/تبويب جديد
        // (window.open) بدل تنقّل مباشر بنفس الإطار -- هاد المسار بيمر عبر
        // WebChromeClient.onCreateWindow، مش WebViewClient.shouldOverrideUrlLoading
        // فوق، فلازم نمنعه صراحة هون كمان (إرجاع false = لا تفتح أي نافذة جديدة).
        web.settings.javaScriptCanOpenWindowsAutomatically = false
        web.settings.setSupportMultipleWindows(false)
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message
            ): Boolean = false
        }
        web.addJavascriptInterface(Bridge(), "Native")
        web.loadUrl("file:///android_asset/index.html")

        // نطلب تركيز WebView فورًا عند الإقلاع (مش بس عند أول ضغطة ريموت
        // بـdispatchKeyEvent تحت) — على بعض أجهزة أندرويد TV/صناديق IPTV ما
        // كان نظام التركيز (Focus) يستقر تلقائيًا على WebView لحالها بعد
        // setContentView، فأول تفاعل (حتى لو ريموت) كان أحيانًا ما يوصل فعليًا
        // غير بعد لمسة فأرة/شاشة تُثبّت التركيز يدويًا. هاد قيد حقيقي بمنصّة
        // أندرويد (مش كل الأجهزة بتسلك نفس السلوك)، فنطلب التركيز صراحة هون
        // كخطوة احترازية إضافية فوق معالجة dispatchKeyEvent الموجودة أصلًا.
        web.post { web.requestFocus() }
    }

    // تحويل كود لغة ISO (en/ar/spa...) لاسم مفهوم للمستخدم (English/العربية/...)
    // — يُستخدم بس لمسارات ExoPlayer (VLC أصلًا بيرجع اسم لغة جاهز بـ
    // TrackDescription.name عبر libVLC نفسها). لو ما قدرنا نفهم الكود، نرجع
    // الكود الخام زي ما هو (أحسن من "Unknown" لكل شي أو قائمة فاضية).
    private fun languageLabelFor(languageCode: String?, fallbackLabel: String?): String {
        if (!fallbackLabel.isNullOrBlank()) return fallbackLabel
        if (languageCode.isNullOrBlank() || languageCode.equals("und", ignoreCase = true)) return "Unknown"
        return try {
            val loc = java.util.Locale.forLanguageTag(languageCode)
            val name = loc.displayName
            if (name.isNullOrBlank() || name.equals(languageCode, ignoreCase = true)) languageCode else name
        } catch (e: Exception) { languageCode }
    }

    // ---------------- جسر الجافاسكربت (Native) ----------------
    // حاليًا: تخزين/قراءة/مسح بيانات تسجيل دخول Xtream (مشفّرة)، وإظهار/إخفاء
    // لوحة المفاتيح البرمجية بشكل صريح فقط (أبدًا من مجرّد تظليل تنقّل بالريموت
    // — هاد بالضبط الدرس المستفاد من علّة "الريموت ميت" بمشروع سابق: استدعاء
    // focus() من جافاسكربت أثناء تنقّل بالريموت فقط (مش من ضغطة OK حقيقية) كان
    // يفعّل لوحة المفاتيح تلقائيًا ويخطف كل أزرار الريموت بعدها. هون صفحة الويب
    // ما تنادي showKeyboard/hideKeyboard إلا صراحة لما المستخدم يدخل/يطلع من
    // وضع "تحرير" حقل فعلي.
    inner class Bridge {
        @JavascriptInterface
        fun saveCreds(json: String) { putS("xtream_creds", json) }
        @JavascriptInterface
        fun getCreds(): String = getS("xtream_creds")
        @JavascriptInterface
        fun clearCreds() { removeS("xtream_creds") }

        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    web.requestFocus()
                    // نأجّل إظهار لوحة المفاتيح خطوة واحدة (post) بعد requestFocus()
                    // مباشرة: requestFocus() ما بيكتمل فوريًا دايمًا (محتاج تمريرة
                    // تخطيط/Layout)، ولو ناديت showSoftInput() قبل ما يستقر التركيز
                    // فعليًا جوا WebView، أندرويد ممكن يتجاهلها بصمت على بعض
                    // الأجهزة — وهاد بالضبط السلوك اللي كان يخلي لوحة المفاتيح ما
                    // تطلع إلا بعد لمسة فأرة/شاشة يدوية تجبر التركيز.
                    web.post {
                        try { imm.showSoftInput(web, android.view.inputmethod.InputMethodManager.SHOW_FORCED) }
                        catch (ignored: Throwable) { }
                    }
                } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun hideKeyboard() {
            runOnUiThread {
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(web.windowToken, 0)
                } catch (ignored: Throwable) { }
            }
        }

        // ---------------- كتالوج ضخم (حتى 300 ألف عنصر): استيراد بخيط خلفي +
        // تخزين مفهرس بـSQLite + قراءة صفحات صغيرة فقط عند الطلب ----------------
        // استيراد كتالوج نوع معيّن (live/vod/series) من رابط player_api.php —
        // يرجع فورًا (العمل الفعلي بخيط خلفي منفصل بـCatalogImport)، وبيبعث
        // تقدّم/انتهاء لصفحة الويب عبر window.onCatalogImportProgress/Done
        @JavascriptInterface
        fun importCatalogAsync(type: String, url: String, categoryIdForAll: String) {
            CatalogImport.start(catalogDb, type, url, categoryIdForAll, object : CatalogImport.Listener {
                override fun onProgress(type: String, imported: Int) {
                    runOnUiThread {
                        try {
                            web.evaluateJavascript(
                                "(function(){ if(window.onCatalogImportProgress) window.onCatalogImportProgress('" + type + "'," + imported + "); })();",
                                null
                            )
                        } catch (ignored: Throwable) { }
                    }
                }
                override fun onDone(type: String, total: Int, error: String?) {
                    runOnUiThread {
                        try {
                            val errJs = if (error == null) "null" else org.json.JSONObject.quote(error)
                            web.evaluateJavascript(
                                "(function(){ if(window.onCatalogImportDone) window.onCatalogImportDone('" + type + "'," + total + "," + errJs + "); })();",
                                null
                            )
                        } catch (ignored: Throwable) { }
                    }
                }
            })
        }
        @JavascriptInterface
        fun queryCatalog(type: String, categoryIdsCsv: String, search: String, offset: Int, limit: Int): String {
            return try {
                val catArg: String? = if (categoryIdsCsv.isEmpty()) null else categoryIdsCsv
                val searchArg: String? = if (search.isEmpty()) null else search
                catalogDb.query(type, catArg, searchArg, offset, limit).toString()
            } catch (e: Exception) { "[]" }
        }
        @JavascriptInterface
        fun catalogCount(type: String, categoryIdsCsv: String, search: String): Long {
            return try {
                val catArg: String? = if (categoryIdsCsv.isEmpty()) null else categoryIdsCsv
                val searchArg: String? = if (search.isEmpty()) null else search
                catalogDb.count(type, catArg, searchArg)
            } catch (e: Exception) { 0L }
        }
        // استعلام وحيد يرجّع عدد كل تصنيف دفعة وحدة (راجع تعليق
        // CatalogDb.countsByCategory لسبب الإضافة) — بدّل بيه buildBrowseCatList
        // بـindex.html بدل ما تنادي catalogCount أعلاه مرة لكل تصنيف
        @JavascriptInterface
        fun catalogCountsByCategory(type: String): String {
            return try {
                val obj = org.json.JSONObject()
                catalogDb.countsByCategory(type).forEach { (catId, n) -> obj.put(catId, n) }
                obj.toString()
            } catch (e: Exception) { "{}" }
        }
        @JavascriptInterface
        fun clearCatalog(type: String) { try { catalogDb.clearType(type) } catch (e: Exception) { } }

        // ---------------- دليل البرامج (EPG / xmltv.php) ----------------
        // نفس أسلوب استيراد الكتالوج بالضبط: يرجع فورًا، الاستيراد الفعلي
        // بخيط خلفي منفصل (EpgImport)، وتقدّم/انتهاء عبر
        // window.onEpgImportProgress/onEpgImportDone
        @JavascriptInterface
        fun importEpgAsync(url: String) {
            EpgImport.start(epgDb, url, object : EpgImport.Listener {
                override fun onProgress(imported: Int) {
                    runOnUiThread {
                        try {
                            web.evaluateJavascript(
                                "(function(){ if(window.onEpgImportProgress) window.onEpgImportProgress(" + imported + "); })();",
                                null
                            )
                        } catch (ignored: Throwable) { }
                    }
                }
                override fun onDone(total: Int, error: String?) {
                    runOnUiThread {
                        try {
                            val errJs = if (error == null) "null" else org.json.JSONObject.quote(error)
                            // وقت آخر استيراد مش بيانات حسّاسة — يتخزّن عادي بـplain
                            // (نفس مبدأ بيانات الكتالوج المؤقتة، راجع تعليق plain فوق)
                            try { plain.edit().putLong("epg_last_import_ts", System.currentTimeMillis()).apply() } catch (ignored: Exception) { }
                            web.evaluateJavascript(
                                "(function(){ if(window.onEpgImportDone) window.onEpgImportDone(" + total + "," + errJs + "); })();",
                                null
                            )
                        } catch (ignored: Throwable) { }
                    }
                }
            })
        }
        @JavascriptInterface
        fun epgNowNextBatch(channelIdsCsv: String, nowTs: Long): String {
            return try { epgDb.nowNextBatch(channelIdsCsv, nowTs).toString() } catch (e: Exception) { "{}" }
        }
        @JavascriptInterface
        fun epgForGrid(channelIdsCsv: String, fromTs: Long, toTs: Long): String {
            return try { epgDb.forChannelsInRange(channelIdsCsv, fromTs, toTs).toString() } catch (e: Exception) { "{}" }
        }
        @JavascriptInterface
        fun epgLastImportTs(): Long {
            return try { plain.getLong("epg_last_import_ts", 0L) } catch (e: Exception) { 0L }
        }
        @JavascriptInterface
        fun clearEpg() { try { epgDb.clearAll() } catch (e: Exception) { } }

        // ---------------- فحص التحديثات (GitHub Releases) ----------------
        // طلب صريح من المستخدم: زر "فحص التحديثات" بالإعدادات بدل ما يحتاج
        // يفحص GitHub يدويًا كل مرة وينزّل APK ويفلشها بنفسه — بضغطة وحدة هون
        // بيفحص، ينزّل، ويفتح شاشة التثبيت مباشرة. يدوي بس (مش تلقائي عند كل
        // فتح للتطبيق) — طلب صريح كمان.
        // رقم الإصدار الحالي (BuildConfig.VERSION_CODE) هو بالضبط رقم تشغيل
        // GitHub Actions (راجع -PappVersionCode=${{ github.run_number }}
        // بـ.github/workflows/build.yml)، ونفس الرقم هو اسم tag كل Release —
        // فمقارنة النسخة بسيطة: رقم tag أحدث Release > رقم النسخة الحالية
        // يعني فيه تحديث، بدون أي ملف نسخة منفصل لازم نحدّثه يدويًا.
        @JavascriptInterface
        fun checkForUpdate() {
            Thread {
                try {
                    // تصريح صريح: أول نسخة من هاي الميزة كانت تستخدم
                    // api.github.com (واجهة GitHub البرمجية)، والمستخدم بعتلي
                    // فيديو حقيقي يوثّق "HTTP 404" منها على جهازه بالذات —
                    // بينما تنزيل كل الإصدارات السابقة عبر github.com نفسها
                    // (رابط releases/download) ضل شغال طول هاي المحادثة
                    // بدون أي مشكلة. يعني الأغلب إنه api.github.com (نطاق
                    // فرعي مختلف تمامًا، ممكن يكون محجوب أو بمسار شبكة مختلف
                    // بمنطقته) هو المحجوب، مش github.com نفسها. الحل: نعتمد
                    // فقط على github.com — صفحة releases/latest بترجع تحويل
                    // (HTTP 302) لعنوان tag الإصدار الفعلي، فنقرأ رقم النسخة
                    // من هاد التحويل بس، بدون ما نلمس api.github.com إطلاقًا.
                    val latestUrl = URL("https://github.com/husamkhaled775-hue/orbit_tv/releases/latest")
                    val conn = latestUrl.openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000
                    conn.readTimeout = 10000
                    conn.instanceFollowRedirects = false
                    conn.requestMethod = "GET"
                    conn.responseCode // نضمن تنفيذ الطلب قبل قراءة الهيدرز
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    val tagName = location?.substringAfterLast('/')
                    val latestVersion = tagName?.toIntOrNull()
                    if (tagName.isNullOrBlank() || latestVersion == null) {
                        throw Exception("Unexpected response from github.com/releases/latest")
                    }
                    val currentVersion = BuildConfig.VERSION_CODE
                    val apkUrl = "https://github.com/husamkhaled775-hue/orbit_tv/releases/download/$tagName/app-debug.apk"
                    val result = org.json.JSONObject()
                        .put("ok", true)
                        .put("currentVersion", currentVersion)
                        .put("latestVersion", latestVersion)
                        .put("updateAvailable", latestVersion > currentVersion)
                        .put("apkUrl", apkUrl)
                    runOnUiThread { runJs("window.onUpdateCheckResult && window.onUpdateCheckResult(" + result.toString() + ")") }
                } catch (e: Exception) {
                    val err = org.json.JSONObject().put("ok", false).put("error", (e.message ?: "network error"))
                    runOnUiThread { runJs("window.onUpdateCheckResult && window.onUpdateCheckResult(" + err.toString() + ")") }
                }
            }.start()
        }

        // تنزيل ملف APK الجديد وفتح شاشة التثبيت الرسمية بأندرويد (نفس الشاشة
        // يلي كانت تطلع لو فلشته يدويًا) — ما منثبته إحنا برمجيًا (أندرويد ما
        // بيسمح لتطبيق عادي يثبت تطبيق ثاني بصمت بدون موافقة المستخدم على أي
        // حال)، بس منوصله لنفس الشاشة بضغطة وحدة بدل ما يدور عالملف بنفسه.
        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String) {
            runOnUiThread {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    !packageManager.canRequestPackageInstalls()) {
                    // أندرويد 8+: لازم المستخدم يفعّل "تثبيت تطبيقات من مصادر
                    // غير معروفة" لهاد التطبيق بالذات قبل ما نقدر نفتح شاشة
                    // التثبيت — نوجهه لشاشة الإعداد المباشرة بدل ما نخليه يدور
                    // عليها بنفسه بقوائم الإعدادات.
                    try {
                        val settingsIntent = Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                        settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(settingsIntent)
                    } catch (ignored: Exception) { }
                    runJs("toast(" + org.json.JSONObject.quote(
                        "فعّل \"السماح بتثبيت تطبيقات من مصادر غير معروفة\" لهذا التطبيق، وبعدين اضغط تحديث مرة ثانية"
                    ) + ")")
                    return@runOnUiThread
                }
                startUpdateDownloadThread(apkUrl)
            }
        }

        private fun startUpdateDownloadThread(apkUrl: String) {
            Thread {
                try {
                    val url = URL(apkUrl)
                    val conn = url.openConnection() as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 15000
                    conn.instanceFollowRedirects = true
                    val total = conn.contentLength
                    val dir = File(cacheDir, "updates")
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = File(dir, "update.apk")
                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(8192)
                            var downloaded = 0L
                            var lastPct = -1
                            // بلاغ حقيقي من المستخدم: ضل عالق على "0%" من غير
                            // أي تقدّم. السبب: لو السيرفر ما رجّع Content-Length
                            // صريح (شائع لما GitHub يحوّل رابط التنزيل لرابط CDN
                            // موقّع)، كان total<=0 وبالتالي ما كنا نرسل أي
                            // تحديث تقدّم إطلاقًا — حتى لو التنزيل عم يصير فعليًا
                            // بالخلفية. هلأ منرسل تحديث كل ربع ثانية دائمًا: نسبة
                            // مئوية لو الحجم الكلي معروف، وإلا عدد الميغابايت
                            // المنزّلة لحد هلأ، عشان الشاشة توري تقدّم حقيقي
                            // بكل الحالات.
                            var lastReportAt = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastReportAt >= 250) {
                                    lastReportAt = now
                                    if (total > 0) {
                                        val pct = ((downloaded * 100) / total).toInt()
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            runOnUiThread { runJs("window.onUpdateDownloadProgress && window.onUpdateDownloadProgress($pct)") }
                                        }
                                    } else {
                                        val mbText = String.format("%.1f", downloaded / 1048576.0) + " MB"
                                        runOnUiThread {
                                            runJs("window.onUpdateDownloadProgressBytes && window.onUpdateDownloadProgressBytes(" +
                                                org.json.JSONObject.quote(mbText) + ")")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    runOnUiThread {
                        try {
                            val apkUri = androidx.core.content.FileProvider.getUriForFile(
                                this@MainActivity, "$packageName.fileprovider", outFile
                            )
                            val installIntent = Intent(Intent.ACTION_VIEW)
                            installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive")
                            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            startActivity(installIntent)
                            runJs("window.onUpdateDownloadProgress && window.onUpdateDownloadProgress(100)")
                        } catch (e: Exception) {
                            runJs("toast(" + org.json.JSONObject.quote(
                                "تعذّر فتح شاشة التثبيت: " + (e.message ?: "")
                            ) + ")")
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        runJs("toast(" + org.json.JSONObject.quote(
                            "فشل تنزيل التحديث: " + (e.message ?: "")
                        ) + ")")
                    }
                }
            }.start()
        }

        // ---------------- مشغّل فيديو حقيقي (ExoPlayer) ----------------
        // رابط البث (http://server/live|movie|series/user/pass/id.ext) يتبنى
        // كامل بالجافاسكربت من بيانات الدخول + نوع العنصر (نفس منطق بناء روابط
        // player_api.php الموجود أصلًا)، وهون منمرره مباشرة لـExoPlayer بشبكة
        // أندرويد الأصلية — ما إله علاقة بمشكلة CORS إطلاقًا (هاي خاصة بـ
        // fetch من المتصفح بس)، فما في داعي يمر عبر بروكسي proxy.local.
        @JavascriptInterface
        fun startPlayback(url: String) {
            runOnUiThread {
                try {
                    playerRequestGen++
                    val myGen = playerRequestGen
                    stopPosTicker()
                    // بلاغ حقيقي من المستخدم (نسخة سابقة): فتح فيلم/مسلسل
                    // (VLC) بعد ما كانت قناة مباشرة (ExoPlayer) شغّالة طلّع
                    // صورة قديمة من مسلسل سابق مع صوت القناة المباشرة لسا
                    // شغّال بالخلفية. وقف تشغيل المحرّك التاني (فوق) صلّح
                    // تداخل الصوت، لكن بلاغ تاني بعده طلّع نفس العرض بالاتجاه
                    // المعاكس: فتح قناة بعد فيلم/مسلسل، الصوت صحيح (قناة)
                    // بس الصورة ضلّت الكادر الأخير من الفيلم/المسلسل. السبب
                    // الحقيقي: vlcVideoLayout متركّب فوق playerView تمامًا
                    // بترتيب root.addView (راجع onCreate)، فحتى لو VLC موقوف
                    // مؤقتًا (pause) مش متوقف تمامًا، الـview نفسه لسا ظاهر
                    // وبيغطي فيديو اللايف يلي تحته بآخر كادر عرضه. الحل
                    // الحقيقي: نخفي الـview نفسه (GONE) مش بس نوقف التشغيل.
                    try { vlcPlayer?.pause() } catch (ignored: Throwable) { }
                    try { vlcVideoLayout.visibility = View.GONE } catch (ignored: Throwable) { }
                    resetExoEngine()
                    val p = ensurePlayer()
                    p.setMediaItem(MediaItem.fromUri(url))
                    p.prepare()
                    p.playWhenReady = true
                    if (myGen == playerRequestGen) notifyPlayerState("buffering", null)
                } catch (e: Exception) {
                    notifyPlayerState("error", e.message ?: "Could not start playback")
                }
            }
        }
        // ملاحظة مهمة (المرحلة الأولى من دمج VLC، محدّثة الآن بعد إضافة خيار
        // ExoPlayer لنفس شاشة الأفلام/المسلسلات): pausePlayback/resumePlayback/
        // seekPlayback/seekByPlayback هاي الأربعة تتصل فقط من مسارات جافاسكربت
        // خاصة بالأفلام/المسلسلات (screen==='player')، البث المباشر ما إله
        // Pause/Seek حقيقي أصلًا (راجع index.html) — فتحويلها حسب vodUsingExo
        // آمن 100%: لو شاشة VOD شغّالة بـExoPlayer (المستخدم اختار "ExoPlayer"
        // بالإعدادات، أو صار تحويل تلقائي بعد فشل VLC)، نوجّه لـexo بدل
        // vlcPlayer. تبقى بنفس الاسم القديم جافاسكربت-يًا، ما في تعديل مطلوب
        // بـindex.html لهاي الأربعة.
        @JavascriptInterface
        fun pausePlayback() {
            runOnUiThread {
                try { if (vodUsingExo) exo?.pause() else vlcPlayer?.pause() } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun resumePlayback() {
            runOnUiThread {
                try { if (vodUsingExo) exo?.play() else vlcPlayer?.play() } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun seekPlayback(positionMs: Long) {
            runOnUiThread {
                try {
                    if (vodUsingExo) { exo?.seekTo(positionMs) } else { vlcPlayer?.time = positionMs }
                } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun seekByPlayback(deltaMs: Long) {
            runOnUiThread {
                try {
                    if (vodUsingExo) {
                        val p = exo ?: return@runOnUiThread
                        val target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
                        p.seekTo(target)
                    } else {
                        val mp = vlcPlayer ?: return@runOnUiThread
                        val target = (mp.time + deltaMs).coerceAtLeast(0L)
                        mp.time = target
                    }
                } catch (ignored: Throwable) { }
            }
        }
        // ---------------- الترجمة ومسار الصوت أثناء تشغيل فيلم/مسلسل ----------------
        // طلب صريح من المستخدم (فيديو مرجعي من تطبيق/جهاز تاني تمامًا، أكّد هو
        // بنفسه إنه مش ALARRAB 8K): قائمة لاختيار الترجمة (Subtitles) ومسار
        // الصوت (Audio) أثناء التشغيل. منقرأ المسارات الحقيقية الموجودة فعليًا
        // بالملف نفسه (مش مخترعة من عندنا) من أي محرّك شغّال حاليًا — vodUsingExo
        // بيحدد ExoPlayer أو VLC، نفس آلية pausePlayback/seekPlayback فوق
        // بالضبط. الـid يرجع كنص دايمًا عشان نميّز شكل ExoPlayer (groupIndex:
        // trackIndex) عن رقم VLC الخام (ممكن يكون سالب لمعنى "تعطيل").
        @JavascriptInterface
        fun listSubtitleTracks(): String {
            return try {
                val arr = org.json.JSONArray()
                if (vodUsingExo) {
                    val tracks = exo?.currentTracks
                    var anySelected = false
                    tracks?.groups?.forEachIndexed { gi, g ->
                        if (g.type == C.TRACK_TYPE_TEXT) {
                            for (ti in 0 until g.length) {
                                val fmt = g.getTrackFormat(ti)
                                val sel = g.isTrackSelected(ti)
                                if (sel) anySelected = true
                                val obj = org.json.JSONObject()
                                obj.put("id", "$gi:$ti")
                                obj.put("label", languageLabelFor(fmt.language, fmt.label))
                                obj.put("selected", sel)
                                arr.put(obj)
                            }
                        }
                    }
                    // ExoPlayer ما بيرجع "Off" ضمن قائمة المسارات تلقائيًا (بعكس
                    // VLC تحت يلي دايمًا بيحط "Disable" جاهزة بقائمته) — نضيفها
                    // إحنا يدويًا حتى يقدر المستخدم يوقف الترجمة لو حابب.
                    if (arr.length() > 0) {
                        val off = org.json.JSONObject()
                        off.put("id", "off")
                        off.put("label", "Off")
                        off.put("selected", !anySelected)
                        val withOff = org.json.JSONArray()
                        withOff.put(off)
                        for (i in 0 until arr.length()) withOff.put(arr.get(i))
                        return withOff.toString()
                    }
                } else {
                    val mp = vlcPlayer
                    val current = mp?.spuTrack ?: -1
                    mp?.spuTracks?.forEach { t ->
                        val obj = org.json.JSONObject()
                        obj.put("id", t.id.toString())
                        obj.put("label", t.name ?: "Unknown")
                        obj.put("selected", t.id == current)
                        arr.put(obj)
                    }
                }
                arr.toString()
            } catch (e: Exception) { "[]" }
        }
        @JavascriptInterface
        fun setSubtitleTrack(id: String) {
            runOnUiThread {
                try {
                    if (vodUsingExo) {
                        val p = exo ?: return@runOnUiThread
                        if (id == "-1" || id == "off") {
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                                .build()
                        } else {
                            val parts = id.split(":")
                            if (parts.size == 2) {
                                val gi = parts[0].toIntOrNull() ?: return@runOnUiThread
                                val ti = parts[1].toIntOrNull() ?: return@runOnUiThread
                                val group = p.currentTracks.groups.getOrNull(gi) ?: return@runOnUiThread
                                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ti))
                                    .build()
                            }
                        }
                    } else {
                        val mp = vlcPlayer ?: return@runOnUiThread
                        val tid = id.toIntOrNull() ?: -1
                        mp.setSpuTrack(tid)
                    }
                } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun listAudioTracks(): String {
            return try {
                val arr = org.json.JSONArray()
                if (vodUsingExo) {
                    val tracks = exo?.currentTracks
                    tracks?.groups?.forEachIndexed { gi, g ->
                        if (g.type == C.TRACK_TYPE_AUDIO) {
                            for (ti in 0 until g.length) {
                                val fmt = g.getTrackFormat(ti)
                                val obj = org.json.JSONObject()
                                obj.put("id", "$gi:$ti")
                                obj.put("label", languageLabelFor(fmt.language, fmt.label))
                                obj.put("selected", g.isTrackSelected(ti))
                                arr.put(obj)
                            }
                        }
                    }
                } else {
                    val mp = vlcPlayer
                    val current = mp?.audioTrack ?: -1
                    mp?.audioTracks?.forEach { t ->
                        val obj = org.json.JSONObject()
                        obj.put("id", t.id.toString())
                        obj.put("label", t.name ?: "Unknown")
                        obj.put("selected", t.id == current)
                        arr.put(obj)
                    }
                }
                arr.toString()
            } catch (e: Exception) { "[]" }
        }
        @JavascriptInterface
        fun setAudioTrack(id: String) {
            runOnUiThread {
                try {
                    if (vodUsingExo) {
                        val p = exo ?: return@runOnUiThread
                        val parts = id.split(":")
                        if (parts.size == 2) {
                            val gi = parts[0].toIntOrNull() ?: return@runOnUiThread
                            val ti = parts[1].toIntOrNull() ?: return@runOnUiThread
                            val group = p.currentTracks.groups.getOrNull(gi) ?: return@runOnUiThread
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, ti))
                                .build()
                        }
                    } else {
                        val mp = vlcPlayer ?: return@runOnUiThread
                        val tid = id.toIntOrNull() ?: return@runOnUiThread
                        mp.setAudioTrack(tid)
                    }
                } catch (ignored: Throwable) { }
            }
        }
        // محرّك ExoPlayer لنفس شاشة الأفلام/المسلسلات (VOD) — اختيار يدوي من
        // المستخدم بالإعدادات ("Player engine") أو تحويل تلقائي بعد فشل VLC
        // (راجع window.onPlayerState بـindex.html). نفس بالضبط منطق
        // startPlayback (البث المباشر) فوق — إعادة استخدام ExoPlayer بين
        // تشغيلات مختلفة غير موثوقة (نفس الدرس المذكور فوق)، فنبني مشغّل جديد
        // كل مرة عبر resetExoEngine()+ensurePlayer() بدل الاعتماد على
        // stop()+setMediaItem() على نفس الـinstance القديم. اسم جديد منفصل
        // (مش startPlayback نفسه) عمدًا، حتى البث المباشر يضل بالضبط متل ما
        // كان بدون أي تأثير جانبي من علم vodUsingExo.
        @JavascriptInterface
        fun startPlaybackExoVod(url: String) {
            runOnUiThread {
                try {
                    vodUsingExo = true
                    playerRequestGen++
                    val myGen = playerRequestGen
                    stopPosTicker()
                    try { vlcPlayer?.pause() } catch (ignored: Throwable) { }
                    try { vlcVideoLayout.visibility = View.GONE } catch (ignored: Throwable) { }
                    resetExoEngine()
                    val p = ensurePlayer()
                    p.setMediaItem(MediaItem.fromUri(url))
                    p.prepare()
                    p.playWhenReady = true
                    if (myGen == playerRequestGen) notifyPlayerState("buffering", null)
                } catch (e: Exception) {
                    notifyPlayerState("error", e.message ?: "Could not start playback")
                }
            }
        }
        @JavascriptInterface
        fun stopPlayback() {
            runOnUiThread {
                playerRequestGen++
                stopPosTicker()
                try { exo?.stop(); exo?.clearMediaItems() } catch (ignored: Throwable) { }
            }
        }

        // ---------------- معاينة فيديو حية بمستطيل صغير جوا قسمي Live/Sport
        // (استبدال شبكة الشعارات بناءً على طلب صريح من المستخدم) ----------------
        // نفس playerView/ExoPlayer بالضبط (startPlayback/stopPlayback فوق)، الفرق
        // الوحيد هون إحنا بس عم نغيّر مقاس/مكان الـview نفسه بدل ملء الشاشة.
        // المستطيل الحقيقي محسوب بجافاسكربت (index.html: syncLivePreviewRect
        // عبر getBoundingClientRect على #bp_video) مش بقيمة ثابتة هون، لأنه
        // الواجهة بتدعم RTL/LTR قابل للتبديل (قد ينعكس مكان القائمة/المعاينة)
        // وأحجام شاشات/كثافات مختلفة.
        //
        // بلاغ حقيقي من المستخدم: الفيديو اشتغل أخيرًا بس "الحجم صغير" —
        // صورة حقيقية (نفس الفيديو) بس بمستطيل أصغر بكتير من مساحة bp_video
        // الفعلية. السبب الحقيقي: كنا نحوّل مستطيل CSS (بكسلات الصفحة) لبكسلات
        // أندرويد الحقيقية بضرب window.devicePixelRatio بجافاسكربت، بافتراض
        // إنه يطابق كثافة شاشة أندرويد (density) المستخدمة فعليًا بمقاييس
        // LayoutParams — افتراض صحيح عادةً عالهواتف، بس كتير صناديق Android TV
        // (نفس فئة الجهاز المذكورة بتعليقات أخرى بهالملف لعلل شبيهة) بتقرّر
        // كثافة واجهة مختلفة عمدًا عن النسبة الحقيقية بين بكسلات WebView
        // ومقاييس الـView الأصلية، فالتحويل كان يطلع مقاس أصغر من الحقيقي.
        //
        // الحل المضمون بغض النظر عن أي كثافة/إعداد جهاز: ما منستخدم
        // devicePixelRatio إطلاقًا. بدل هيك، جافاسكربت بيبعت المستطيل كنسب
        // مئوية (0 إلى 1) من مساحة WebView نفسها (window.innerWidth/Height —
        // نفس إحداثيات getBoundingClientRect تمامًا، فلا تحويل وحدات أصلًا)،
        // وهون منضرب هالنسب بأبعاد root الحقيقية بالبكسل (root.width/height،
        // نفس حاوية FrameLayout الجذرية يلي playerView وweb الاثنين أبناء
        // مباشرين فيها وبنفس المقاس MATCH_PARENT) — فالنتيجة مضمونة تطابق
        // تناسبيًا بغض النظر عن أي كثافة شاشة أو إعداد جهاز غير عادي.
        @JavascriptInterface
        fun setLivePreviewRectFrac(leftFrac: Double, topFrac: Double, widthFrac: Double, heightFrac: Double) {
            runOnUiThread {
                try {
                    val rw = root.width
                    val rh = root.height
                    if (rw <= 0 || rh <= 0 || widthFrac <= 0.0 || heightFrac <= 0.0) {
                        lastPreviewRectDebug = "rectFrac SKIPPED rw=$rw rh=$rh frac=$leftFrac,$topFrac,$widthFrac,$heightFrac"
                        return@runOnUiThread
                    }
                    val leftPx = (leftFrac * rw).toInt()
                    val topPx = (topFrac * rh).toInt()
                    val widthPx = (widthFrac * rw).toInt()
                    val heightPx = (heightFrac * rh).toInt()
                    if (widthPx <= 0 || heightPx <= 0) {
                        lastPreviewRectDebug = "rectFrac SKIPPED widthPx=$widthPx heightPx=$heightPx"
                        return@runOnUiThread
                    }
                    val lp = FrameLayout.LayoutParams(widthPx, heightPx, Gravity.TOP or Gravity.START)
                    lp.leftMargin = leftPx
                    lp.topMargin = topPx
                    playerView.layoutParams = lp
                    // صندوق المعاينة غالبًا أقرب للمربع (مش 16:9 متل الفيديو الحقيقي)،
                    // فوضع FIT الافتراضي كان يرسم الفيديو بحجمه الحقيقي (بالنسبة الصحيحة)
                    // ويسيب فراغ فاضي حوله جوا الصندوق — هاد بالضبط اللي المستخدم
                    // قصده بـ"الفيديو مش قد المساحة المخصصة اله". ZOOM بيكبّر الفيديو
                    // (بقص بسيط بالأطراف) لحتى يملأ الصندوق كامل بدون أي فراغ.
                    playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    // بنسجّل root الحقيقي + المحسوب هون، وبعدين نقرأ
                    // playerView.width/height الفعلية بـpost() (بعد ما يصير
                    // layout pass فعلي) — عشان نتأكد الـLayoutParams انطبقت
                    // صح ومش انعكست/تجوهلت من مكان تاني بالكود
                    root.post {
                        lastPreviewRectDebug = "root=${rw}x${rh} computed=${widthPx}x${heightPx}@$leftPx,$topPx " +
                            "actualPV=${playerView.width}x${playerView.height}@${playerView.left},${playerView.top}"
                    }
                } catch (ignored: Throwable) { }
            }
        }
        @JavascriptInterface
        fun exitLivePreviewMode() {
            runOnUiThread {
                try {
                    playerView.layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
                    )
                    // رجّع وضع العرض الطبيعي (FIT) للشاشة الكاملة — هونيك الصندوق
                    // أصلا نفس نسبة الفيديو تقريبًا فما في داعي لأي قص.
                    playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                } catch (ignored: Throwable) { }
            }
        }

        // ---------------- مشغّل VLC المدمج (أفلام/مسلسلات — المرحلة الأولى)
        // ----------------
        // اسم جديد (startPlaybackVlc/stopPlaybackVlc) بدل التعديل على
        // startPlayback/stopPlayback الأصليين لأنهم مشتركين مع البث المباشر
        // (openLiveOverlay بـindex.html يستخدمهم كمان) — ما بدنا نلمس البث
        // المباشر إطلاقًا بهاي المرحلة.
        @JavascriptInterface
        fun startPlaybackVlc(url: String) {
            runOnUiThread {
                try {
                    vodUsingExo = false
                    stopVlcPosTicker()
                    // نفس درس الصوت/الصورة المتقاطعين (راجع تعليق startPlayback
                    // فوق): لازم نتأكد محرّك اللايف (ExoPlayer) واقف كمان قبل ما
                    // نبدأ فيلم/مسلسل جديد، مش بس محرّك VLC نفسه — بلاغ حقيقي
                    // من المستخدم طلّع صورة فيلم قديمة مع صوت قناة مباشرة شغّالة
                    // بالخلفية بنفس اللحظة.
                    try { exo?.stop() } catch (ignored: Throwable) { }
                    // نغطي الفيديو بستارة سودة ونوقف التشغيل السابق قبل ما
                    // نبدأ الجديد — يمنع ظهور كادر الفيلم السابق (راجع تعليق
                    // resetVlcEngine فوق لتفاصيل ليش هاي الطريقة بالذات، بعد
                    // ما طريقة أولى بإعادة بناء السطح سبّبت صورة سودة دائمة).
                    resetVlcEngine()
                    val mp = ensureVlcPlayer()
                    val media = VlcMedia(libVlc, Uri.parse(url))
                    media.setHWDecoderEnabled(true, false)
                    // المستخدم طلب تسريع بداية التشغيل (كانت ~5 ثواني). قبل
                    // هيك كنا حطينا :network-caching وشلناها لأننا ظنيناها
                    // سبب التجمّد — لكن اتضح لاحقًا (بعد بنية 60) إنه السبب
                    // الحقيقي كان بإعادة استخدام نفس MediaPlayer القديم
                    // (resetVlcEngine فوق)، مش هاد الخيار. هلأ وقد صلحنا السبب
                    // الحقيقي، منرجّع تخفيف متحفظ لمهلة التخزين المؤقت
                    // (الافتراضي بـlibVLC أعلى من هيك بكثير) لتقليل وقت
                    // الانتظار قبل ما يبلّش العرض، بدون ما ننزلها لصفر (يلي
                    // ممكن يسبب تقطيع/buffering متكرر لو النت متذبذب).
                    media.addOption(":network-caching=300")
                    // ملاحظة: جرّبنا هون كمان تلميح :demux مبني على امتداد
                    // الملف (container_extension) لتوفير خطوة فحص libVLC
                    // للحاوية — بس المستخدم أكّد إنه زاد التأخير بدل ما يخفّفه
                    // (بناء 64)، فرجعناه بدون هاد التلميح، وخلّينا libVLC يفحص
                    // الحاوية لحاله متل الأصل.
                    mp.media = media
                    media.release()
                    vlcPlaybackStartedAtMs = System.currentTimeMillis()
                    vlcLastStartupMs = -1L
                    vlcFirstBufferingAtMs = 0L
                    vlcLastConnectMs = -1L
                    vlcLastBufferMs = -1L
                    vlcLastInputKbps = -1f
                    vlcLastDemuxKbps = -1f
                    vlcLastReadKB = -1L
                    vlcLastRawProbeKBps = -1f
                    vlcLastRawProbeBytes = -1L
                    vlcLastRawProbeMs = -1L
                    vlcFirstVoutAtMs = 0L
                    vlcLastPreVoutMs = -1L
                    vlcLastPostVoutMs = -1L
                    mp.play()
                    startVlcStatsPoll()
                    runRawHttpProbe(url)
                    notifyVlcPlayerState("buffering", null)
                } catch (e: Exception) {
                    notifyVlcPlayerState("error", e.message ?: "Could not start VLC playback")
                }
            }
        }
        @JavascriptInterface
        fun stopPlaybackVlc() {
            runOnUiThread {
                stopVlcPosTicker()
                try { vlcPlayer?.stop() } catch (ignored: Throwable) { }
            }
        }

        // تشغيل الرابط بمشغّل فيديو خارجي مثبّت على الجهاز (VLC/MX Player) بدل
        // المشغّل الداخلي — طلب صريح من المستخدم بعد تكرار مشاكل التشغيل
        // الداخلي على جهازه الحقيقي: مشغّلات خارجية متخصصة مجرّبة ومستقرة على
        // كل هالفئة من الأجهزة، فبدل ما نلاحق كل علّة فك تشفير/شبكة بأنفسنا،
        // نسلّم رابط البث لتطبيق متخصص عبر Intent قياسي (ACTION_VIEW)، تمامًا
        // متل أي تطبيق IPTV تجاري آخر بيعمل "External Player" support.
        @JavascriptInterface
        fun openExternalPlayer(url: String, playerKey: String) {
            runOnUiThread {
                try {
                    val probe = Intent(Intent.ACTION_VIEW)
                    probe.setDataAndType(Uri.parse(url), "video/*")
                    val explicitPkg = when (playerKey) {
                        "vlc" -> "org.videolan.vlc"
                        "mx" -> "com.mxtech.videoplayer.ad" // نسخة MX Player المجانية (الأشيع)
                        else -> null
                    }
                    // "auto" (أو تطبيق محدد غير مثبّت): لازم نحدّد حزمة (package)
                    // وحيدة بأنفسنا ونمررها بالـIntent، مش نسيبها فاضية — طلب
                    // صريح من المستخدم بعد ما شاف نافذة "Open with..." (اختيار
                    // أندرويد التلقائي) تطلع كل مرة لما في أكثر من تطبيق فيديو
                    // مثبّت على جهازه، وقال حرفيًا "لا اريد ذلك اطلاقا". حل
                    // resolveAutoPlayerPackage تحت.
                    val pkg = explicitPkg ?: resolveAutoPlayerPackage(probe)
                    val intent = Intent(Intent.ACTION_VIEW)
                    intent.setDataAndType(Uri.parse(url), "video/*")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pkg != null) intent.setPackage(pkg)
                    try {
                        startActivity(intent)
                    } catch (notFound: Exception) {
                        if (pkg != null) {
                            // التطبيق المحدّد (صريح أو محفوظ سابقًا من auto) انحذف أو
                            // تعطّل — ننسى أي اختيار محفوظ ونجرّب أي مشغّل فيديو تاني
                            // مثبّت بدل ما نفشل بصمت بالكامل
                            plain.edit().remove(AUTO_PLAYER_PKG_KEY).apply()
                            val fallback = Intent(Intent.ACTION_VIEW)
                            fallback.setDataAndType(Uri.parse(url), "video/*")
                            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            try {
                                startActivity(fallback)
                                runJs("toast(" + org.json.JSONObject.quote(
                                    (if (playerKey == "vlc") "VLC" else if (playerKey == "mx") "MX Player" else "the selected player") + " is not installed — opened with another available player"
                                ) + ")")
                            } catch (e2: Exception) {
                                runJs("toast(" + org.json.JSONObject.quote(
                                    (if (playerKey == "vlc") "VLC" else if (playerKey == "mx") "MX Player" else "the selected player") + " is not installed on this device"
                                ) + ")")
                            }
                        } else {
                            runJs("toast(" + org.json.JSONObject.quote("No video player app found on this device") + ")")
                        }
                    }
                } catch (e: Exception) {
                    runJs("toast(" + org.json.JSONObject.quote("Could not open external player: " + (e.message ?: "")) + ")")
                }
            }
        }

        // فتح رابط (تريلر يوتيوب من TMDB مثلًا) بتطبيق خارجي — بدون تحديد
        // نوع MIME متل openExternalPlayer فوق (هاد رابط صفحة ويب عادي، مش
        // ملف فيديو مباشر)، فأندرويد نفسه بيوجّهه لتطبيق يوتيوب المثبّت
        // (شبه مضمون موجود على أي جهاز Android TV) أو للمتصفح كخيار بديل.
        @JavascriptInterface
        fun openUrlExternally(url: String) {
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (e: Exception) {
                    runJs("toast(" + org.json.JSONObject.quote("Could not open the trailer link") + ")")
                }
            }
        }

        // يلقّط حزمة تطبيق فيديو وحيدة لتشغيل "auto" (أي مشغّل مثبّت) بدل ما
        // يسيب الـpackage فاضي — تاركها فاضية كانت تخلي أندرويد يعرض نافذة
        // اختيار ("Open with...") كل مرة إذا في أكثر من تطبيق فيديو مثبّت،
        // وهاد بالضبط يلي رفضه المستخدم. منفضّل تطبيق معروف ومجرّب (VLC أو
        // MX) لو موجود، وإلا أول تطبيق فيديو حقيقي موجود عالجهاز، ومنحفظ
        // الاختيار (plain SharedPreferences) عشان يضل نفس التطبيق ثابت بين
        // مرة وتانية، مش يتغيّر عشوائيًا كل مرة.
        private val AUTO_PLAYER_PKG_KEY = "auto_player_pkg"
        private fun resolveAutoPlayerPackage(probe: Intent): String? {
            return try {
                val candidates = packageManager.queryIntentActivities(probe, 0)
                    .mapNotNull { it.activityInfo?.packageName }.distinct()
                if (candidates.isEmpty()) return null
                val saved = plain.getString(AUTO_PLAYER_PKG_KEY, null)
                if (saved != null && candidates.contains(saved)) return saved
                val preferred = listOf(
                    "org.videolan.vlc", "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro"
                )
                val chosen = preferred.firstOrNull { candidates.contains(it) } ?: candidates.first()
                plain.edit().putString(AUTO_PLAYER_PKG_KEY, chosen).apply()
                chosen
            } catch (e: Exception) { null }
        }
    }

    private fun runJs(js: String) {
        try { web.evaluateJavascript(js, null) } catch (ignored: Throwable) { }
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
            // أزرار التشغيل/الإيقاف المخصّصة الموجودة على أغلب ريموتات IPTV
            // (Play/Pause/Stop/FastForward/Rewind) — مسار منفصل عن أزرار
            // التنقّل العادية (onNativeNavKey) لأنها مش أسهم اتجاه، ومعناها
            // بشاشة المشغّل فقط (تشغيل/إيقاف/تقديم/تأخير/إغلاق)
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_STOP,
            android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (!web.hasFocus()) web.requestFocus()
                try {
                    web.evaluateJavascript(
                        "(function(){ if(window.onNativeMediaKey) window.onNativeMediaKey(" +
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

    // نوقف التشغيل الفعلي (نص إشارة الشبكة/الديكودر) لما التطبيق يروح للخلفية
    // — ما منحرر ExoPlayer بالكامل هون (onDestroy أسفل) حتى رجوع المستخدم
    // السريع (تبديل تطبيقات) ما يضطر يعيد تحميل الرابط من الصفر، بس التشغيل
    // الفعلي (playWhenReady) لازم يوقف احترامًا لاستهلاك الشبكة/البطارية
    override fun onPause() {
        super.onPause()
        try { exo?.playWhenReady = false } catch (ignored: Throwable) { }
        try { vlcPlayer?.pause() } catch (ignored: Throwable) { }
    }

    override fun onDestroy() {
        stopPosTicker()
        try { exo?.release() } catch (ignored: Throwable) { }
        exo = null
        stopVlcPosTicker()
        try { vlcPlayer?.stop() } catch (ignored: Throwable) { }
        try { vlcPlayer?.detachViews() } catch (ignored: Throwable) { }
        try { vlcPlayer?.release() } catch (ignored: Throwable) { }
        vlcPlayer = null
        try { libVlc.release() } catch (ignored: Throwable) { }
        super.onDestroy()
    }
}
