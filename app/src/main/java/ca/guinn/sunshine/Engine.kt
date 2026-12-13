package ca.guinn.sunshine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

enum class Kind { VERDICT, POWDER, POWDER_RETRY, ROAD, RELOAD, LEAVE, SNAPSHOT }

object Engine {

    fun run(ctx: Context, kind: Kind) {
        val p = Prefs(ctx)
        val now = ZonedDateTime.now(Z)
        val today = now.toLocalDate().toString()

        val rep = runCatching { ResortFeed.fetch() }.getOrNull()
        if (rep != null) {
            Ledger(ctx).add(rep)
            digest(ctx, p, rep)
        }

        when (kind) {
            Kind.SNAPSHOT -> {}

            Kind.VERDICT -> {
                val fc = OpenMeteo.fetch()
                val v = Logic.verdict(fc, p.powderCm, now)
                p.putFloat("vf_${v.day}", v.overnight.toFloat())
                val avy = runCatching { AvCan.fetch() }.getOrNull()
                val body = buildString {
                    append(v.line)
                    if (v.up.reasons.isNotEmpty()) append("\nUp: ").append(v.up.reasons.joinToString("; "))
                    if (v.home.reasons.isNotEmpty()) append("\nHome: ").append(v.home.reasons.joinToString("; "))
                    avy?.days?.firstOrNull()?.let { append("\nAvy ${it.label}: alp ${it.alp} / tl ${it.tln} / btl ${it.btl}") }
                }
                Notifier.send(ctx, 10, v.word + " — " + v.day.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }, body)
            }

            Kind.POWDER, Kind.POWDER_RETRY -> {
                if (p.str("powDone") == today) return
                if (rep == null || !rep.isToday()) {
                    if (kind == Kind.POWDER_RETRY) p.log("powder check: resort report not updated yet")
                    return
                }
                p.putStr("powDone", today)
                val s12 = rep.s12 ?: 0
                val fcst = p.float("vf_$today", -1f)
                val beat = fcst >= 0 && s12 - fcst >= 5
                if (s12 >= p.powderCm || beat) {
                    val avy = runCatching { AvCan.fetch() }.getOrNull()
                    val body = buildString {
                        append("Overnight $s12 · 24h ${rep.s24 ?: "?"} · 7d ${rep.s7 ?: "?"} · base ${rep.base ?: "?"} cm")
                        if (fcst >= 0) append("\nForecast was ~${f1(fcst.toDouble())} cm" + if (beat) " — storm overdelivered" else "")
                        avy?.days?.firstOrNull()?.let {
                            append("\nAvy alpine ${it.alp}")
                            if (it.alpLevel >= 3) append(" ⚠ Dive/Wild West: bring your judgment")
                        }
                    }
                    Notifier.send(ctx, 11, "Powder: $s12 cm overnight", body)
                }
            }

            Kind.ROAD -> {
                val key = p.key511
                if (key.isBlank()) return
                val items = Roads.fetch(key)
                for (it in items.filter { r -> r.severe && !p.seen(r.id) }) {
                    p.markSeen(it.id)
                    Notifier.send(ctx, 2000 + (it.id.hashCode() and 0xfff), "Road: Calgary ⇄ Sunshine", it.text)
                }
            }

            Kind.RELOAD -> {
                val fc = OpenMeteo.fetch()
                val sun = fc[Pts.SUN.key] ?: return
                val t = now.toEpochSecond()
                val last3 = sun.sum(sun.snow, t - 3 * 3600, t)
                val tag = "reload_$today"
                if (last3 >= 3 && p.str(tag).isEmpty()) {
                    p.putStr(tag, "1")
                    val next3 = sun.sum(sun.snow, t, t + 3 * 3600)
                    Notifier.send(
                        ctx, 13, "Reloading: ~${f1(last3)} cm last 3h",
                        "Model says ~${f1(next3)} cm more by ${hhmm(t + 3 * 3600)}. Fresh tracks on a second lap."
                    )
                }
            }

            Kind.LEAVE -> {
                val fc = OpenMeteo.fetch()
                val d = now.toLocalDate()
                val a = Logic.windowRisk(fc, Logic.at(d, 15), Logic.at(d, 16))
                val b = Logic.windowRisk(fc, Logic.at(d, 16), Logic.at(d, 18))
                val c = Logic.windowRisk(fc, Logic.at(d, 18), Logic.at(d, 20))
                val msg: String? = when {
                    a.score < 1.0 && b.score >= 2.5 ->
                        "Leave by 3:30 — it gets worse after 4. " + b.reasons.firstOrNull().orEmpty()
                    a.score >= 2.5 && c.score < a.score - 1.5 ->
                        "Rough now (${a.reasons.firstOrNull().orEmpty()}); better after 6. Have a beer."
                    a.score >= 2.5 && b.score < a.score - 1.5 ->
                        "Rough at 3 (${a.reasons.firstOrNull().orEmpty()}); eases 4–6."
                    else -> null
                }
                if (msg != null) {
                    Notifier.send(ctx, 14, "Drive home window", msg + "\n3pm ${a.label} · 4–6 ${b.label} · 6–8 ${c.label}")
                }
            }
        }
    }

    /** "Since you last looked" digest — fires each time another deltaCm of season snow piles up unseen. */
    private fun digest(ctx: Context, p: Prefs, rep: Report) {
        val total = rep.total ?: return
        val viewed = p.viewedTotal
        if (viewed < 0) return
        if (total >= p.nextDigestAt) {
            p.nextDigestAt = total + p.deltaCm
            Notifier.send(
                ctx, 15, "+${total - viewed} cm since you last looked",
                "Sunshine 24h ${rep.s24 ?: "?"} · 7d ${rep.s7 ?: "?"} · base ${rep.base ?: "?"} cm"
            )
        }
    }
}

data class Slot(val h: Int, val m: Int, val kind: Kind)

object Scheduler {
    private val weekend = listOf(
        Slot(5, 45, Kind.ROAD), Slot(6, 0, Kind.POWDER), Slot(6, 30, Kind.POWDER_RETRY),
        Slot(6, 45, Kind.ROAD), Slot(7, 15, Kind.ROAD), Slot(7, 45, Kind.POWDER_RETRY),
        Slot(10, 30, Kind.RELOAD), Slot(12, 30, Kind.RELOAD),
        Slot(13, 45, Kind.ROAD), Slot(14, 30, Kind.LEAVE),
        Slot(15, 15, Kind.ROAD), Slot(16, 0, Kind.ROAD), Slot(16, 45, Kind.ROAD)
    )
    private val weekday = listOf(Slot(7, 30, Kind.SNAPSHOT), Slot(11, 0, Kind.SNAPSHOT), Slot(17, 0, Kind.SNAPSHOT))

    fun slotsFor(d: LocalDate): List<Slot> = when (d.dayOfWeek) {
        DayOfWeek.SATURDAY -> weekend + Slot(20, 0, Kind.VERDICT)
        DayOfWeek.SUNDAY -> weekend
        DayOfWeek.FRIDAY -> weekday + Slot(20, 0, Kind.VERDICT)
        else -> weekday
    }

    fun next(now: ZonedDateTime): Pair<ZonedDateTime, Kind> {
        for (i in 0..8) {
            val d = now.toLocalDate().plusDays(i.toLong())
            for (s in slotsFor(d).sortedBy { it.h * 60 + it.m }) {
                val t = d.atTime(s.h, s.m).atZone(Z)
                if (t.isAfter(now.plusSeconds(30))) return t to s.kind
            }
        }
        return now.plusHours(6) to Kind.SNAPSHOT
    }

    fun exactAllowed(ctx: Context): Boolean {
        val am = ctx.getSystemService(AlarmManager::class.java)
        return Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
    }

    fun schedule(ctx: Context) {
        val (t, kind) = next(ZonedDateTime.now(Z))
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, AlarmReceiver::class.java).putExtra("kind", kind.name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val ms = t.toInstant().toEpochMilli()
        if (exactAllowed(ctx)) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        }
        Prefs(ctx).nextAlarm = t.format(DateTimeFormatter.ofPattern("EEE HH:mm")) + " · " +
            kind.name.lowercase().replace('_', ' ')
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        val kind = runCatching { Kind.valueOf(intent.getStringExtra("kind") ?: "SNAPSHOT") }.getOrDefault(Kind.SNAPSHOT)
        Scheduler.schedule(ctx)
        val pending = goAsync()
        Thread {
            try {
                Engine.run(ctx, kind)
            } catch (e: Throwable) {
                Prefs(ctx).log("${kind.name.lowercase()} failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }.start()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Scheduler.schedule(context.applicationContext)
    }
}
