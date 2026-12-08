package com.orbittv.app

import android.content.ContentValues
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors

/**
 * استيراد دليل البرامج (EPG) من رابط xmltv.php الخاص باشتراك Xtream —
 * نفس مبدأ CatalogImport.kt بالضبط (Streaming Parser على خيط خلفي منفصل،
 * دفعات صغيرة لقاعدة البيانات) بس لصيغة XML بدل JSON: ملف xmltv الكامل ممكن
 * يحوي عشرات آلاف عناصر <programme> (كل قنوات الاشتراك × عدة أيام قدّام)،
 * فما منحمّله كـString واحد بالذاكرة ولا منبني DOM كامل له — XmlPullParser
 * (Streaming) يقرأ عنصر عنصر ويكتب دفعة كل 1000 برنامج مباشرة بـEpgDb.
 *
 * توقيت xmltv: كل سطر <programme start="yyyyMMddHHmmss +ZZZZ" ...> بيحمل
 * فارق توقيته (offset) جوا النص نفسه حسب معيار XMLTV القياسي — فتحويله
 * لـepoch UTC صحيح ما بيحتاج أي افتراض توقيت من عندنا. المشكلة الواقعية
 * اللي المستخدم ذكرها (فرق ساعة/ساعتين) بتصير لما سيرفر المزوّد نفسه يكتب
 * فارق توقيت غلط جوا الملف (شائع عند بعض مزوّدي IPTV) — هاد قيد بيانات
 * المصدر نفسه، مش خطأ بالتحليل هون، ولهيك أضفنا تصحيح يدوي اختياري
 * (SettingsStore.epgOffsetMinutes) يُطبَّق عند العرض/الاستعلام بالجافاسكربت،
 * مش هون وقت التخزين — هيك لو المستخدم غيّر التصحيح لاحقًا ما في داعي
 * لإعادة استيراد كامل ملف الـEPG من جديد.
 */
object EpgImport {
    private val executor = Executors.newSingleThreadExecutor()

    interface Listener {
        fun onProgress(imported: Int)
        fun onDone(total: Int, error: String?)
    }

    // صيغ أوقات XMLTV الشائعة: "yyyyMMddHHmmss Z" (الأغلبية)، وبعض الملفات
    // بترجع بدون ثواني أو بدون فارق توقيت — نجرّب عدة صيغ بالترتيب
    private val FORMATS = listOf(
        "yyyyMMddHHmmss Z",
        "yyyyMMddHHmm Z",
        "yyyyMMddHHmmss",
        "yyyyMMdd"
    )
    private fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val s = raw.trim()
        for (fmt in FORMATS) {
            try {
                val sdf = SimpleDateFormat(fmt, Locale.US)
                return sdf.parse(s)?.time ?: continue
            } catch (ignored: Exception) { }
        }
        return 0L
    }

    fun start(db: EpgDb, url: String, listener: Listener) {
        executor.execute {
            var imported = 0
            try {
                db.clearAll()
                val stream = fetchRawStream(url) ?: throw Exception("connection failed")
                val parser: XmlPullParser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(InputStreamReader(stream, "UTF-8"))

                var batch = ArrayList<ContentValues>(1000)
                var inProgramme = false
                var curChannel = ""
                var curStart = 0L
                var curStop = 0L
                var curTitle = ""
                var curDesc = ""
                var curTextTarget = "" // "title" أو "desc" أو "" (نص جوا عنصر ما يهمنا)

                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            when (parser.name) {
                                "programme" -> {
                                    inProgramme = true
                                    curChannel = parser.getAttributeValue(null, "channel") ?: ""
                                    curStart = parseXmltvTime(parser.getAttributeValue(null, "start"))
                                    curStop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                                    curTitle = ""
                                    curDesc = ""
                                }
                                "title" -> if (inProgramme) curTextTarget = "title"
                                "desc" -> if (inProgramme) curTextTarget = "desc"
                            }
                        }
                        XmlPullParser.TEXT -> {
                            if (inProgramme && curTextTarget.isNotEmpty()) {
                                val t = parser.text ?: ""
                                if (curTextTarget == "title" && curTitle.isEmpty()) curTitle = t
                                else if (curTextTarget == "desc" && curDesc.isEmpty()) curDesc = t
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            when (parser.name) {
                                "title", "desc" -> curTextTarget = ""
                                "programme" -> {
                                    inProgramme = false
                                    if (curChannel.isNotEmpty() && curTitle.isNotEmpty() && curStart > 0 && curStop > curStart) {
                                        val cv = ContentValues()
                                        cv.put("channel_id", curChannel)
                                        cv.put("title", curTitle)
                                        cv.put("start_ts", curStart)
                                        cv.put("stop_ts", curStop)
                                        cv.put("desc", curDesc)
                                        batch.add(cv)
                                        imported++
                                    }
                                    if (batch.size >= 1000) {
                                        db.insertBatch(batch)
                                        batch = ArrayList(1000)
                                        listener.onProgress(imported)
                                    }
                                }
                            }
                        }
                    }
                    ev = parser.next()
                }
                if (batch.isNotEmpty()) db.insertBatch(batch)
                try { stream.close() } catch (ignored: Exception) { }
                listener.onDone(imported, null)
            } catch (e: Exception) {
                listener.onDone(imported, e.message ?: "epg import failed")
            }
        }
    }

    // نفس منطق البروكسي/الاستيراد الآخرين بالضبط (تتبّع تحويل http<->https
    // يدويًا) — مكتوب هون كمساعد مستقل لأن الاستيراد يحتاج InputStream خام
    private fun fetchRawStream(url0: String): InputStream? {
        var target = url0
        var c: HttpURLConnection
        var redirects = 0
        while (true) {
            c = URL(target).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 180000 // ملف xmltv الكامل ممكن ياخد وقت أطول من استدعاء عادي
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ORBITTV")
            val code = c.responseCode
            if (code in 300..399 && redirects < 6) {
                val loc = c.getHeaderField("Location")
                if (loc.isNullOrEmpty()) break
                target = if (loc.startsWith("http://") || loc.startsWith("https://")) loc else URL(URL(target), loc).toString()
                redirects++
                continue
            }
            break
        }
        return if (c.responseCode in 200..299) c.inputStream else null
    }
}
