package com.orbittv.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * قاعدة بيانات SQLite محلية لتخزين كتالوج Xtream الكامل (قنوات مباشرة/أفلام/
 * مسلسلات) — ضرورة حقيقية لاشتراكات ضخمة (تصل لـ300 ألف عنصر): إبقاء هاد الكم
 * بالذاكرة (مصفوفة جافاسكربت أو حتى List كوتلن واحدة كاملة) يسبب بطء أو إغلاق
 * مفاجئ خصوصًا على أجهزة برام منخفض (1-2GB). هون نخزّن ونفهرس على القرص
 * (SQLite — نفس المحرك يلي Room مبني فوقه، بس بدون طبقة Room/معالج annotation
 * الإضافية، لتقليل مخاطر فشل بناء لا نقدر نشخّصه محليًا بهالبيئة)، ونرجّع صفحات
 * صغيرة فقط عند الطلب (queryPage أسفل)، وما يبنى أي عنصر واجهة (DOM بجافاسكربت)
 * إلا للصفحة المطلوبة فعليًا — راجع CatalogImport.kt للاستيراد الفعلي
 * (Streaming Parser على خيط خلفي يكتب دفعات مباشرة هون بدون تحميل كل الكتالوج
 * بالذاكرة دفعة وحدة).
 */
class CatalogDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "orbit_catalog.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE items (" +
                "uid TEXT PRIMARY KEY, " +
                "type TEXT NOT NULL, " +
                "category_id TEXT NOT NULL DEFAULT '', " +
                "name TEXT NOT NULL, " +
                "name_lower TEXT NOT NULL, " +
                "icon TEXT NOT NULL DEFAULT '', " +
                "rating TEXT NOT NULL DEFAULT '', " +
                "year TEXT NOT NULL DEFAULT '', " +
                "stream_id INTEGER NOT NULL DEFAULT 0, " +
                // epg_channel_id: بس للقنوات المباشرة — المفتاح اللي بيربط
                // القناة ببرامجها بجدول EPG (راجع EpgDb.kt)؛ فاضي للأفلام/المسلسلات
                "epg_channel_id TEXT NOT NULL DEFAULT '', " +
                // امتداد الحاوية (mp4/mkv/ts...) — لازم لبناء رابط تشغيل الفيلم/
                // الحلقة الصحيح (راجع container_extension بـCatalogImport.kt)
                "container_extension TEXT NOT NULL DEFAULT '', " +
                // تاريخ إضافة العنصر بسيرفر المزوّد (حقل "added" بردود Xtream،
                // ثواني يونكس) — طلب صريح من المستخدم: بانر الهوم كان يدور بس
                // على أول 4-6 عناصر من أول تصنيف (ترتيب عشوائي حسب السيرفر)،
                // مش فعليًا "أحدث المضاف". هاد العمود بيخلينا نرتب تنازليًا
                // ونختار فعليًا الأحدث إضافة. لو السيرفر ما بيرجّع هالحقل، تضل
                // القيمة 0 لكل شي وما يتغيّر أي سلوك قديم (تدهور آمن).
                "added_at INTEGER NOT NULL DEFAULT 0" +
                ")"
        )
        db.execSQL("CREATE INDEX idx_type_cat ON items(type, category_id)")
        db.execSQL("CREATE INDEX idx_name_lower ON items(name_lower)")
        db.execSQL("CREATE INDEX idx_type_added ON items(type, added_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // من 3 لـ4: إضافة عمود added_at بس (ALTER TABLE)، مش حذف/إعادة بناء
        // الجدول كامل — لو عملنا DROP+onCreate هون كان رح يفرض على كل
        // مستخدم حالي إعادة استيراد الكتالوج الكامل من جديد أول ما يفتح
        // Movies/Series بعد هالتحديث (ممكن يكون بطيء لاشتراكات كبيرة)،
        // وهاد بالضبط نوع التراجع يلي المستخدم اشتكى منه قبل هيك بزر
        // Refresh (راجع تعليق refreshCatalogAndCleanup بـindex.html).
        // ALTER TABLE ADD COLUMN يحافظ على كل البيانات المستوردة مسبقًا
        // (added_at بتضل 0 للسطور القديمة لحد ما تنعاد استيرادها طبيعيًا).
        if (oldVersion < 4) {
            try { db.execSQL("ALTER TABLE items ADD COLUMN added_at INTEGER NOT NULL DEFAULT 0") } catch (ignored: Exception) { }
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_type_added ON items(type, added_at)") } catch (ignored: Exception) { }
        }
    }

    fun clearType(type: String) {
        try { writableDatabase.delete("items", "type=?", arrayOf(type)) } catch (ignored: Exception) { }
    }

    // تُستدعى من CatalogImport على دفعات (مش كل الكتالوج دفعة وحدة) جوا معاملة
    // واحدة لكل دفعة — أسرع بكثير من إدخال سطر سطر، وآمنة لو انقطع الاستيراد
    fun insertBatch(rows: List<ContentValues>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (cv in rows) db.insertWithOnConflict("items", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            try { db.endTransaction() } catch (ignored: Exception) { }
        }
    }

    fun count(type: String, categoryIdsCsv: String?, search: String? = null): Long {
        return try {
            val (where, args) = whereFor(type, categoryIdsCsv, search)
            readableDatabase.rawQuery("SELECT COUNT(*) FROM items WHERE $where", args).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        } catch (e: Exception) { 0L }
    }

    // بلاغ حقيقي من المستخدم: فتح قسم Live/Movies/Series حاسس إنه بطيء، بدو
    // "يدخل فورًا". السبب الحقيقي: buildBrowseCatList() بـindex.html كانت
    // تنادي catalogCount() (الدالة فوق) مرة منفصلة لكل تصنيف — باشتراكات
    // IPTV الحقيقية ممكن يوصل عدد التصنيفات لمئات (خصوصًا Live)، وكل نداء
    // جافاسكربت->Java عبر جسر WebView إله كلفة ثابتة حقيقية (مش بس كلفة
    // استعلام SQLite نفسه، يلي مفهرس وسريع أصلًا)، فمئات النداءات المتتالية
    // بالخيط الرئيسي (UI thread) قبل أي رسم فعلي = تجميد محسوس عند الفتح.
    // الحل: استعلام GROUP BY وحيد يرجّع عدد كل تصنيف دفعة وحدة، بدل نداء
    // منفصل لكل تصنيف — من N+1 نداء إلى نداء وحيد.
    fun countsByCategory(type: String): Map<String, Long> {
        val out = HashMap<String, Long>()
        try {
            readableDatabase.rawQuery(
                "SELECT category_id, COUNT(*) FROM items WHERE type=? GROUP BY category_id",
                arrayOf(type)
            ).use { c ->
                while (c.moveToNext()) {
                    out[c.getString(0) ?: ""] = c.getLong(1)
                }
            }
        } catch (e: Exception) { }
        return out
    }

    private fun whereFor(type: String, categoryIdsCsv: String?, search: String?): Pair<String, Array<String>> {
        val where = StringBuilder("type=?")
        val args = mutableListOf(type)
        if (!categoryIdsCsv.isNullOrEmpty()) {
            val ids = categoryIdsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (ids.isNotEmpty()) {
                where.append(" AND category_id IN (")
                where.append(ids.joinToString(",") { "?" })
                where.append(")")
                args.addAll(ids)
            }
        }
        if (!search.isNullOrEmpty()) {
            where.append(" AND name_lower LIKE ?")
            args.add("%" + search.lowercase() + "%")
        }
        return Pair(where.toString(), args.toTypedArray())
    }

    fun query(type: String, categoryIdsCsv: String?, search: String?, offset: Int, limit: Int): JSONArray {
        val out = JSONArray()
        try {
            val (where, args) = whereFor(type, categoryIdsCsv, search)
            val fullArgs = (args.toList() + listOf(limit.toString(), offset.toString())).toTypedArray()
            readableDatabase.rawQuery(
                "SELECT uid,type,category_id,name,icon,rating,year,stream_id,epg_channel_id,container_extension FROM items " +
                    "WHERE $where ORDER BY name_lower LIMIT ? OFFSET ?",
                fullArgs
            ).use { c ->
                while (c.moveToNext()) {
                    val o = JSONObject()
                    o.put("uid", c.getString(0) ?: "")
                    o.put("type", c.getString(1) ?: "")
                    o.put("category_id", c.getString(2) ?: "")
                    o.put("name", c.getString(3) ?: "")
                    o.put("icon", c.getString(4) ?: "")
                    o.put("rating", c.getString(5) ?: "")
                    o.put("year", c.getString(6) ?: "")
                    o.put("stream_id", c.getLong(7))
                    o.put("epg_channel_id", c.getString(8) ?: "")
                    o.put("container_extension", c.getString(9) ?: "")
                    out.put(o)
                }
            }
        } catch (e: Exception) { }
        return out
    }

    // طلب صريح من المستخدم: بانر الهوم (والصفوف "الأحدث") بدها تعرض فعليًا
    // أحدث الأفلام/المسلسلات المضافة بالاشتراك، مش بس أول تصنيف بترتيب
    // عشوائي. هون نرتب تنازليًا حسب added_at (تاريخ إضافة العنصر بسيرفر
    // المزوّد نفسه) عبر كل التصنيفات. لو السيرفر ما بيرجّع "added" إطلاقًا
    // (added_at=0 للكل)، النتيجة بترجع بترتيب الإدراج العادي بقاعدة البيانات
    // — نفس سلوك قديم آمن، مش أسوأ من قبل.
    fun queryNewest(type: String, limit: Int): JSONArray {
        val out = JSONArray()
        try {
            readableDatabase.rawQuery(
                "SELECT uid,type,category_id,name,icon,rating,year,stream_id,epg_channel_id,container_extension FROM items " +
                    "WHERE type=? ORDER BY added_at DESC LIMIT ?",
                arrayOf(type, limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val o = JSONObject()
                    o.put("uid", c.getString(0) ?: "")
                    o.put("type", c.getString(1) ?: "")
                    o.put("category_id", c.getString(2) ?: "")
                    o.put("name", c.getString(3) ?: "")
                    o.put("icon", c.getString(4) ?: "")
                    o.put("rating", c.getString(5) ?: "")
                    o.put("year", c.getString(6) ?: "")
                    o.put("stream_id", c.getLong(7))
                    o.put("epg_channel_id", c.getString(8) ?: "")
                    o.put("container_extension", c.getString(9) ?: "")
                    out.put(o)
                }
            }
        } catch (e: Exception) { }
        return out
    }
}
