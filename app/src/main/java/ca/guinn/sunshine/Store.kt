package ca.guinn.sunshine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("sunshine", Context.MODE_PRIVATE)

    var key511: String
        get() = sp.getString("key511", "") ?: ""
        set(v) = sp.edit().putString("key511", v.trim()).apply()
    var powderCm: Int
        get() = sp.getInt("powderCm", 10)
        set(v) = sp.edit().putInt("powderCm", v).apply()
    var deltaCm: Int
        get() = sp.getInt("deltaCm", 15)
        set(v) = sp.edit().putInt("deltaCm", v).apply()
    var viewedTotal: Int
        get() = sp.getInt("viewedTotal", -1)
        set(v) = sp.edit().putInt("viewedTotal", v).apply()
    var nextDigestAt: Int
        get() = sp.getInt("nextDigestAt", Int.MAX_VALUE)
        set(v) = sp.edit().putInt("nextDigestAt", v).apply()
    var nextAlarm: String
        get() = sp.getString("nextAlarm", "not scheduled") ?: ""
        set(v) = sp.edit().putString("nextAlarm", v).apply()

    fun str(k: String): String = sp.getString(k, "") ?: ""
    fun putStr(k: String, v: String) = sp.edit().putString(k, v).apply()
    fun float(k: String, def: Float): Float = sp.getFloat(k, def)
    fun putFloat(k: String, v: Float) = sp.edit().putFloat(k, v).apply()

    fun seen(id: String): Boolean = sp.getStringSet("seenRoad", emptySet())!!.contains(id)
    fun markSeen(id: String) {
        val s = HashSet(sp.getStringSet("seenRoad", emptySet())!!)
        if (s.size > 300) s.clear()
        s.add(id)
        sp.edit().putStringSet("seenRoad", s).apply()
    }

    fun log(line: String) {
        val ts = ZonedDateTime.now(Z).format(DateTimeFormatter.ofPattern("EEE HH:mm"))
        val old = str("log").split("\n").filter { it.isNotBlank() }.take(14)
        putStr("log", (listOf("$ts  $line") + old).joinToString("\n"))
    }
}

data class Snap(
    val ts: Long, val updated: String, val s12: Int?, val s24: Int?, val s7: Int?,
    val total: Int?, val base: Int?
)

class Ledger(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "ledger.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE snap (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, updated TEXT, " +
                "s12 INTEGER, s24 INTEGER, s7 INTEGER, total INTEGER, base INTEGER)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    /** Stores the report only if it differs from the last stored one. Returns true if new. */
    fun add(r: Report): Boolean {
        val last = recent(1).firstOrNull()
        if (last != null && last.updated == r.updated && last.total == r.total && last.base == r.base) return false
        val cv = ContentValues()
        cv.put("ts", System.currentTimeMillis() / 1000)
        cv.put("updated", r.updated)
        r.s12?.let { cv.put("s12", it) }
        r.s24?.let { cv.put("s24", it) }
        r.s7?.let { cv.put("s7", it) }
        r.total?.let { cv.put("total", it) }
        r.base?.let { cv.put("base", it) }
        writableDatabase.insert("snap", null, cv)
        return true
    }

    private fun q(sql: String, args: Array<String>): List<Snap> {
        val out = ArrayList<Snap>()
        readableDatabase.rawQuery(sql, args).use { c ->
            fun n(i: Int): Int? = if (c.isNull(i)) null else c.getInt(i)
            while (c.moveToNext()) {
                out.add(Snap(c.getLong(0), c.getString(1) ?: "", n(2), n(3), n(4), n(5), n(6)))
            }
        }
        return out
    }

    private val cols = "ts, updated, s12, s24, s7, total, base"

    fun recent(n: Int): List<Snap> = q("SELECT $cols FROM snap ORDER BY id DESC LIMIT $n", arrayOf())

    /** Latest snapshot taken at or before the given epoch. */
    fun before(epoch: Long): Snap? =
        q("SELECT $cols FROM snap WHERE ts <= ? ORDER BY id DESC LIMIT 1", arrayOf(epoch.toString())).firstOrNull()
}

object Notifier {
    private const val CH = "ski_alerts"

    fun ensure(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Ski alerts", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "Verdicts, powder, road blockers, leave-now"
            nm.createNotificationChannel(ch)
        }
    }

    fun send(ctx: Context, id: Int, title: String, body: String) {
        ensure(ctx)
        Prefs(ctx).log("$title — ${body.lineSequence().firstOrNull() ?: ""}")
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_sun)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(id, n)
    }
}
