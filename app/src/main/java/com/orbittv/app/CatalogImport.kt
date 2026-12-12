package com.orbittv.app

import android.content.ContentValues
import android.util.JsonReader
import android.util.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * استيراد كتالوج Xtream (قنوات مباشرة/أفلام/مسلسلات) بخيط خلفي منفصل، بقراءة
 * JSON بأسلوب Streaming (android.util.JsonReader) — ما نحمّل رد السيرفر الكامل
 * كـString واحد ولا كـList كوتلن واحدة بالذاكرة؛ كل عنصر يتقرأ ويتخزّن بدفعات
 * صغيرة (500 سطر) مباشرة بقاعدة بيانات CatalogDb، فاستهلاك الذاكرة يضل تقريبًا
 * ثابت حتى لو الكتالوج 300 ألف عنصر. هاد ضروري لأجهزة الرام المنخفض (1-2GB):
 * تحميل هالكم كـJS array أو حتى Kotlin List واحدة بالذاكرة كان رح يسبب بطء
 * شديد أو إغلاق مفاجئ (نفاد الذاكرة).
 */
object CatalogImport {
    private val executor = Executors.newSingleThreadExecutor()

    interface Listener {
        fun onProgress(type: String, imported: Int)
        fun onDone(type: String, total: Int, error: String?)
    }

    fun start(db: CatalogDb, type: String, url: String, categoryIdForAll: String, listener: Listener) {
        executor.execute {
            var imported = 0
            try {
                db.clearType(type)
                val stream = fetchRawStream(url) ?: throw Exception("connection failed")
                val reader = JsonReader(InputStreamReader(stream, "UTF-8"))
                var batch = ArrayList<ContentValues>(500)
                reader.beginArray()
                while (reader.hasNext()) {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); continue }
                    reader.beginObject()
                    var name = ""
                    var icon = ""
                    var rating = ""
                    var year = ""
                    var streamId = 0L
                    var catId = categoryIdForAll
                    var epgChannelId = ""
                    // امتداد الحاوية (mp4/mkv/ts...) — ضروري لبناء رابط تشغيل الفيلم
                    // الصحيح (movie/user/pass/id.EXT)؛ أغلب سيرفرات Xtream ترجعه
                    // فعليًا برد get_vod_streams نفسه (مش بس get_vod_info)، فنخزّنه
                    // هون من أول استيراد بدل ما نضطر نسوي طلب إضافي لكل فيلم على حدا
                    var containerExt = ""
                    // تاريخ الإضافة (حقل "added" بردود Xtream، ثواني يونكس كنص) —
                    // طلب صريح من المستخدم: بانر الهوم بدو يعرض فعليًا أحدث
                    // المضاف، مش أول عنصر بأول تصنيف. لو الحقل مش موجود أو مش
                    // رقم صحيح، تضل القيمة 0 (تدهور آمن — راجع CatalogDb.queryNewest).
                    var addedAt = 0L
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "stream_id", "series_id" -> streamId = readLong(reader)
                            "name" -> name = readString(reader)
                            "stream_icon", "cover" -> icon = readString(reader)
                            "rating", "rating_5based" -> { val v = readString(reader); if (rating.isEmpty()) rating = v }
                            "year" -> year = readString(reader)
                            "releaseDate", "release_date" -> { val v = readString(reader); if (year.isEmpty() && v.length >= 4) year = v.substring(0, 4) }
                            "category_id" -> { val v = readString(reader); if (v.isNotEmpty()) catId = v }
                            "container_extension" -> containerExt = readString(reader)
                            "added" -> addedAt = readLong(reader)
                            // epg_channel_id: مفتاح ربط القناة المباشرة بجدول EPG
                            // (xmltv) — موجود بس بردود get_live_streams
                            "epg_channel_id" -> epgChannelId = readString(reader)
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (name.isNotEmpty() && streamId > 0) {
                        val cv = ContentValues()
                        cv.put("uid", type + "_" + streamId)
                        cv.put("type", type)
                        cv.put("category_id", catId)
                        cv.put("name", name)
                        cv.put("name_lower", name.lowercase())
                        cv.put("icon", icon)
                        cv.put("rating", rating)
                        cv.put("year", year)
                        cv.put("stream_id", streamId)
                        cv.put("epg_channel_id", epgChannelId)
                        cv.put("container_extension", containerExt)
                        cv.put("added_at", addedAt)
                        batch.add(cv)
                        imported++
                    }
                    if (batch.size >= 500) {
                        db.insertBatch(batch)
                        batch = ArrayList(500)
                        listener.onProgress(type, imported)
                    }
                }
                reader.endArray()
                if (batch.isNotEmpty()) db.insertBatch(batch)
                reader.close()
                try { stream.close() } catch (ignored: Exception) { }
                listener.onDone(type, imported, null)
            } catch (e: Exception) {
                listener.onDone(type, imported, e.message ?: "import failed")
            }
        }
    }

    // نفس منطق البروكسي بـMainActivity (تتبّع تحويل http<->https يدويًا —
    // HttpURLConnection ما بتتابعه تلقائيًا)، مكتوب هون كمساعد مستقل لأنه
    // الاستيراد يحتاج InputStream خام للقراءة التدريجية، مش رد جاهز كامل
    private fun fetchRawStream(url0: String): InputStream? {
        var target = url0
        var c: HttpURLConnection
        var redirects = 0
        while (true) {
            c = URL(target).openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 120000 // كتالوج ضخم (300 ألف عنصر) ممكن ياخد وقت أطول من استدعاء عادي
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

    private fun readString(reader: JsonReader): String {
        return try {
            if (reader.peek() == JsonToken.NULL) { reader.nextNull(); "" } else reader.nextString()
        } catch (e: Exception) {
            try { reader.skipValue() } catch (ignored: Exception) { }
            ""
        }
    }
    private fun readLong(reader: JsonReader): Long {
        return try {
            if (reader.peek() == JsonToken.NULL) { reader.nextNull(); 0L } else reader.nextString().toDoubleOrNull()?.toLong() ?: 0L
        } catch (e: Exception) {
            try { reader.skipValue() } catch (ignored: Exception) { }
            0L
        }
    }
}
