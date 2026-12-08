package com.orbittv.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * قاعدة بيانات SQLite محلية لدليل البرامج (EPG) المستخرج من xmltv.php —
 * نفس فلسفة CatalogDb.kt بالضبط: ملف xmltv.php ممكن يكون ضخم جدًا (تفريغ
 * كامل لعشرات/مئات القنوات لعدة أيام قدّام)، فبنخزّنه مفهرسًا على القرص بدل
 * إبقائه بالذاكرة، ونجيب بس الصفوف المطلوبة فعليًا (برنامج حالي/تالي لقناة،
 * أو نافذة زمنية لشاشة الدليل الشبكي) — راجع EpgImport.kt للاستيراد الفعلي
 * (Streaming Parser على خيط خلفي).
 */
class EpgDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "orbit_epg.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE programs (" +
                "channel_id TEXT NOT NULL, " +
                "title TEXT NOT NULL, " +
                "start_ts INTEGER NOT NULL, " + // epoch ms، UTC حقيقي (محسوب من فارق التوقيت المضمّن بملف xmltv)
                "stop_ts INTEGER NOT NULL, " +
                "desc TEXT NOT NULL DEFAULT ''" +
                ")"
        )
        // الاستعلامان الأساسيان (الحالي/التالي لقناة، ونافذة زمنية لعدة قنوات)
        // كلاهما يفلتر بـchannel_id أولًا — فهرس مركّب يغطي الاثنين معًا
        db.execSQL("CREATE INDEX idx_channel_start ON programs(channel_id, start_ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS programs")
        onCreate(db)
    }

    fun clearAll() {
        try { writableDatabase.delete("programs", null, null) } catch (ignored: Exception) { }
    }

    fun insertBatch(rows: List<ContentValues>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (cv in rows) db.insert("programs", null, cv)
            db.setTransactionSuccessful()
        } finally {
            try { db.endTransaction() } catch (ignored: Exception) { }
        }
    }

    // البرنامج الحالي + التالي لدفعة قنوات دفعة وحدة (أسرع بكثير من استعلام
    // لكل قناة لحالها عند رسم صفحة كاملة من بطاقات القنوات)
    fun nowNextBatch(channelIdsCsv: String, nowTs: Long): JSONObject {
        val out = JSONObject()
        val ids = channelIdsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (ids.isEmpty()) return out
        try {
            val ph = ids.joinToString(",") { "?" }
            // الحالي: start<=now<stop. التالي: أقرب start>=now بنفس القناة.
            readableDatabase.rawQuery(
                "SELECT channel_id,title,start_ts,stop_ts,desc FROM programs " +
                    "WHERE channel_id IN ($ph) AND start_ts<=? AND stop_ts>? ORDER BY start_ts",
                (ids + listOf(nowTs.toString(), nowTs.toString())).toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val chId = c.getString(0)
                    val o = out.optJSONObject(chId) ?: JSONObject().also { out.put(chId, it) }
                    o.put("current", programJson(c, 1, 2, 3, 4))
                }
            }
            readableDatabase.rawQuery(
                "SELECT channel_id,title,start_ts,stop_ts,desc FROM programs " +
                    "WHERE channel_id IN ($ph) AND start_ts>? ORDER BY channel_id,start_ts",
                (ids + listOf(nowTs.toString())).toTypedArray()
            ).use { c ->
                val seen = HashSet<String>()
                while (c.moveToNext()) {
                    val chId = c.getString(0)
                    if (!seen.add(chId)) continue // أول صف لكل قناة بس (الأقرب زمنيًا بسبب ORDER BY)
                    val o = out.optJSONObject(chId) ?: JSONObject().also { out.put(chId, it) }
                    o.put("next", programJson(c, 1, 2, 3, 4))
                }
            }
        } catch (e: Exception) { }
        return out
    }

    // نافذة زمنية كاملة (لشاشة الدليل الشبكي) لدفعة قنوات
    fun forChannelsInRange(channelIdsCsv: String, fromTs: Long, toTs: Long): JSONObject {
        val out = JSONObject()
        val ids = channelIdsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (ids.isEmpty()) return out
        try {
            val ph = ids.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT channel_id,title,start_ts,stop_ts,desc FROM programs " +
                    "WHERE channel_id IN ($ph) AND stop_ts>? AND start_ts<? ORDER BY channel_id,start_ts",
                (ids + listOf(fromTs.toString(), toTs.toString())).toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val chId = c.getString(0)
                    val arr = out.optJSONArray(chId) ?: JSONArray().also { out.put(chId, it) }
                    arr.put(programJson(c, 1, 2, 3, 4))
                }
            }
        } catch (e: Exception) { }
        return out
    }

    private fun programJson(c: android.database.Cursor, titleCol: Int, startCol: Int, stopCol: Int, descCol: Int): JSONObject {
        val o = JSONObject()
        o.put("title", c.getString(titleCol) ?: "")
        o.put("start", c.getLong(startCol))
        o.put("stop", c.getLong(stopCol))
        o.put("desc", c.getString(descCol) ?: "")
        return o
    }
}
