package ca.guinn.sunshine

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {

    private lateinit var content: LinearLayout
    private val bg = Color.parseColor("#0E1116")
    private val cardBg = Color.parseColor("#171C24")
    private val fg = Color.parseColor("#E6EDF3")
    private val dim = Color.parseColor("#8FA3BF")
    private val accent = Color.parseColor("#FFB547")
    private val good = Color.parseColor("#5FD39A")
    private val warn = Color.parseColor("#FFB547")
    private val bad = Color.parseColor("#FF6B6B")

    private class Bundle5(
        val rep: Result<Report>, val fc: Result<Forecast>, val avy: Result<Avy>,
        val roads: Result<List<RoadItem>>?, val sinceViewed: Int?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notifier.ensure(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        Scheduler.schedule(this)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(bg)
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(14), dp(18), dp(14), dp(40))
        scroll.addView(content)
        setContentView(scroll)
        window.statusBarColor = bg
        load()
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun load() {
        content.removeAllViews()
        text(content, "Sunshine Run Sheet", 24f, fg, bold = true)
        text(content, "Loading conditions…", 14f, dim)
        val p = Prefs(this)
        Thread {
            val rep = runCatching { ResortFeed.fetch() }
            val fc = runCatching { OpenMeteo.fetch() }
            val avy = runCatching { AvCan.fetch() }
            val roads = if (p.key511.isBlank()) null else runCatching { Roads.fetch(p.key511) }
            var since: Int? = null
            rep.getOrNull()?.let { r ->
                Ledger(this).add(r)
                val t = r.total
                if (t != null) {
                    if (p.viewedTotal >= 0) since = t - p.viewedTotal
                    p.viewedTotal = t
                    p.nextDigestAt = t + p.deltaCm
                }
            }
            val b = Bundle5(rep, fc, avy, roads, since)
            runOnUiThread { if (!isFinishing) render(b) }
        }.start()
    }

    private fun render(b: Bundle5) {
        content.removeAllViews()
        val p = Prefs(this)
        val now = ZonedDateTime.now(Z)
        text(content, "Sunshine Run Sheet", 24f, fg, bold = true)
        text(content, "Updated " + now.format(DateTimeFormatter.ofPattern("EEE MMM d, HH:mm")), 12f, dim)
        space(content, 10)

        // ---- Verdict
        val fc = b.fc.getOrNull()
        val verdict = fc?.let { Logic.verdict(it, p.powderCm, now) }
        run {
            val c = card("Next ski day")
            if (verdict != null) {
                val col = when {
                    verdict.word.startsWith("POWDER") -> good
                    verdict.up.score >= 2.5 || verdict.home.score >= 2.5 -> warn
                    else -> fg
                }
                text(c, verdict.word, 26f, col, bold = true)
                text(c, verdict.line, 14f, fg)
            } else {
                text(c, "Forecast unavailable: ${b.fc.exceptionOrNull()?.message}", 14f, bad)
            }
        }

        // ---- Snow ledger
        run {
            val c = card("Snow ledger · resort report")
            val r = b.rep.getOrNull()
            if (r == null) {
                text(c, "Resort feed failed: ${b.rep.exceptionOrNull()?.message}", 14f, bad)
            } else {
                text(c, "Overnight ${r.s12 ?: "–"}   24h ${r.s24 ?: "–"}   7d ${r.s7 ?: "–"}", 20f, fg, bold = true, mono = true)
                text(c, "Base ${r.base ?: "–"} cm · season ${r.total ?: "–"} cm", 15f, fg, mono = true)
                b.sinceViewed?.let {
                    text(c, if (it > 0) "+$it cm since you last looked" else "No new snow since you last looked", 15f, if (it > 0) good else dim, bold = it > 0)
                }
                val fcst = p.float("vf_${now.toLocalDate()}", -1f)
                if (fcst >= 0 && r.isToday() && r.s12 != null) {
                    val d = r.s12 - fcst
                    text(c, "Forecast vs actual: ~${f1(fcst.toDouble())} → ${r.s12} cm (" + (if (d >= 0) "+" else "") + f1(d.toDouble()) + ")", 14f, if (d >= 5) good else dim)
                }
                val led = Ledger(this)
                val dayAgo = led.before(now.toEpochSecond() - 20 * 3600)
                val oldBase = dayAgo?.base
                val nowBase = r.base
                val new24 = r.s24
                if (oldBase != null && nowBase != null && new24 != null) {
                    val jump = nowBase - oldBase
                    if (jump > new24 + 5) text(c, "Base jumped $jump cm vs $new24 new — report correction or wind loading", 13f, warn)
                }
                text(c, "${r.weather ?: ""} · ${r.tempNow?.let { f1(it) } ?: "?"}°C (high ${r.tempHigh?.let { f1(it) } ?: "?"}) · lifts ${r.liftsOpen ?: "?"}/${r.liftsTotal ?: "?"} · runs ${r.runsOpen ?: "?"}/${r.runsTotal ?: "?"}", 13f, dim)
                text(c, "Report time ${r.updated}" + if (!r.isToday()) "  (not updated today yet — resort posts 5–11am)" else "", 12f, dim)
                r.notes?.takeIf { it.isNotBlank() }?.let { text(c, it.take(400), 13f, dim) }
                val hist = led.recent(6)
                if (hist.size > 1) {
                    space(c, 6)
                    text(c, "History", 12f, dim, bold = true)
                    val f = DateTimeFormatter.ofPattern("EEE HH:mm")
                    for (s in hist) {
                        val t = Instant.ofEpochSecond(s.ts).atZone(Z).format(f)
                        text(c, "$t  12h ${s.s12 ?: "–"} 24h ${s.s24 ?: "–"} 7d ${s.s7 ?: "–"} base ${s.base ?: "–"}", 12f, dim, mono = true)
                    }
                }
            }
        }

        // ---- Mountain forecast
        if (fc != null && verdict != null) {
            val c = card("Mountain forecast · Sunshine 2400 m")
            val sun = fc[Pts.SUN.key]!!
            val t = now.toEpochSecond()
            val blocks = listOf(
                "Next 6h" to (t to t + 6 * 3600),
                "Next 24h" to (t to t + 24 * 3600),
                "Next 72h" to (t to t + 72 * 3600)
            )
            text(c, blocks.joinToString("   ") { (n, r) -> "$n ${f1(sun.sum(sun.snow, r.first, r.second))}" } + " cm", 16f, fg, mono = true)
            val d = verdict.day
            val fl = sun.max(sun.freeze, Logic.at(d, 8), Logic.at(d, 16))
            val g = sun.max(sun.gust, Logic.at(d, 8), Logic.at(d, 16))
            val tmin = sun.avg(sun.temp, Logic.at(d, 8), Logic.at(d, 16))
            text(c, "Ski day: avg ${tmin?.let { f1(it) } ?: "?"}°C · gusts to ${g?.toInt() ?: "?"} km/h · freezing level ${fl?.toInt() ?: "?"} m", 14f, fg)
            if (g != null && g >= 60) text(c, "Wind holds possible on upper lifts (Divide, Angel, Goat's Eye)", 13f, warn)
            val cgy = fc[Pts.CGY.key]
            if (cgy != null) {
                val cs = cgy.sum(cgy.snow, t, t + 24 * 3600)
                val ss = sun.sum(sun.snow, t, t + 24 * 3600)
                if (cs > ss + 2) text(c, "Upslope pattern: Calgary gets ${f1(cs)} cm, hill only ${f1(ss)}. Snow on your driveway ≠ snow at Sunshine.", 13f, warn)
            }
            val banff = fc[Pts.BANFF.key]
            if (banff != null) {
                val vl = banff.avg(banff.cloudLow, Logic.at(d, 9), Logic.at(d, 12))
                val sc = sun.avg(sun.cloud, Logic.at(d, 9), Logic.at(d, 12))
                if (vl != null && sc != null && vl >= 70 && sc <= 40) text(c, "Inversion likely: grey in the valley, sun up top.", 13f, good)
                else if (sc != null && sc >= 85 && verdict.daySnow < 1) text(c, "Flat light likely — tree runs (Wawa, Wolverine) over alpine.", 13f, dim)
            }
        }

        // ---- Drive
        run {
            val c = card("Drive · Calgary ⇄ Sunshine")
            if (verdict != null) {
                riskLine(c, "Up 6–9am", verdict.up)
                riskLine(c, "Home 3–7pm", verdict.home)
                if (fc != null) {
                    val d = verdict.day
                    val hours = (15..19).map { h ->
                        val r = Logic.windowRisk(fc, Logic.at(d, h), Logic.at(d, h + 1))
                        "${h - 12}pm ${r.label}"
                    }
                    text(c, hours.joinToString(" · "), 13f, dim, mono = true)
                }
            }
            when {
                b.roads == null -> text(c, "Add a free 511 Alberta developer key below for live closures & incidents.", 13f, dim)
                b.roads.isFailure -> text(c, "511 failed: ${b.roads.exceptionOrNull()?.message}", 13f, bad)
                else -> {
                    val items = b.roads.getOrNull().orEmpty()
                    if (items.isEmpty()) text(c, "511: nothing reported on the corridor", 14f, good)
                    for (it in items) text(c, "• " + it.text, 13f, if (it.severe) bad else fg)
                }
            }
            link(c, "511 Alberta map & cameras", "https://511.alberta.ca")
        }

        // ---- Avalanche
        run {
            val c = card("Avalanche · Dive & Wild West")
            val a = b.avy.getOrNull()
            if (a == null) {
                text(c, "Avalanche Canada failed: ${b.avy.exceptionOrNull()?.message}", 14f, bad)
            } else {
                text(c, a.title, 15f, fg, bold = true)
                for (d in a.days.take(3)) {
                    val col = when (d.alpLevel) { 1 -> good; 2 -> fg; 3 -> warn; 0 -> dim; else -> bad }
                    text(c, "${d.label}: alp ${d.alp} · tl ${d.tln} · btl ${d.btl}", 14f, col, mono = true)
                }
                if (a.highlights.isNotBlank()) text(c, a.highlights.take(350), 13f, dim)
                link(c, "Full forecast", a.url)
            }
        }

        // ---- Alerts
        run {
            val c = card("Alerts")
            text(c, "Next check: ${p.nextAlarm}", 14f, fg)
            text(c, "Fri/Sat 8pm verdict · Sat/Sun 6am powder (≥${p.powderCm} cm or beats forecast by 5) · road blockers 5:45–7:15 & 1:45–4:45 · 10:30/12:30 reload · 2:30 leave-now · +${p.deltaCm} cm unseen digest", 12f, dim)
            if (!Scheduler.exactAllowed(this)) {
                text(c, "Exact alarms are off — checks may drift.", 13f, warn)
                button(c, "Allow exact alarms") {
                    if (Build.VERSION.SDK_INT >= 31) startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                }
            }
            button(c, "Send tonight's verdict now (test)") {
                Toast.makeText(this, "Checking…", Toast.LENGTH_SHORT).show()
                Thread {
                    val msg = runCatching { Engine.run(applicationContext, Kind.VERDICT); "Sent" }.getOrElse { "Failed: ${it.message}" }
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                }.start()
            }
            button(c, "Battery settings (set Unrestricted)") {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            val log = p.str("log")
            if (log.isNotBlank()) {
                space(c, 6)
                text(c, "Recent", 12f, dim, bold = true)
                text(c, log, 12f, dim, mono = true)
            }
        }

        // ---- Settings
        run {
            val c = card("Settings")
            val key = edit(c, "511 Alberta key", p.key511, false)
            val pow = edit(c, "Powder alert (cm overnight)", p.powderCm.toString(), true)
            val del = edit(c, "Unseen-snow digest (cm)", p.deltaCm.toString(), true)
            button(c, "Save") {
                p.key511 = key.text.toString()
                pow.text.toString().toIntOrNull()?.let { p.powderCm = it.coerceIn(1, 80) }
                del.text.toString().toIntOrNull()?.let { p.deltaCm = it.coerceIn(3, 100) }
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
                load()
            }
            link(c, "Get a 511 key (free account)", "https://511.alberta.ca/my511/register")
            link(c, "Sunshine conditions & lifts", "https://www.skibanff.com/conditions")
        }

        button(content, "Refresh") { load() }
    }

    // ---------- tiny view kit ----------

    private fun riskLine(parent: LinearLayout, label: String, r: Risk) {
        val col = when (r.label) { "clean" -> good; "watch" -> warn; else -> bad }
        text(parent, "$label: ${r.label.uppercase()}", 16f, col, bold = true)
        if (r.reasons.isNotEmpty()) text(parent, r.reasons.joinToString("; "), 13f, dim)
    }

    private fun card(title: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(dp(14), dp(12), dp(14), dp(12))
        val d = GradientDrawable()
        d.setColor(cardBg)
        d.cornerRadius = dp(12).toFloat()
        c.background = d
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(12)
        content.addView(c, lp)
        val t = text(c, title.uppercase(), 11f, accent, bold = true)
        t.letterSpacing = 0.08f
        return c
    }

    private fun text(parent: LinearLayout, s: CharSequence, sp: Float, color: Int, bold: Boolean = false, mono: Boolean = false): TextView {
        val t = TextView(this)
        t.text = s
        t.textSize = sp
        t.setTextColor(color)
        val face = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        t.setTypeface(face, if (bold) Typeface.BOLD else Typeface.NORMAL)
        t.setPadding(0, dp(3), 0, dp(3))
        parent.addView(t)
        return t
    }

    private fun space(parent: LinearLayout, h: Int) {
        val v = View(this)
        parent.addView(v, LinearLayout.LayoutParams(1, dp(h)))
    }

    private fun button(parent: LinearLayout, label: String, onClick: () -> Unit) {
        val btn = Button(this)
        btn.text = label
        btn.isAllCaps = false
        btn.gravity = Gravity.CENTER
        btn.setOnClickListener { onClick() }
        parent.addView(btn)
    }

    private fun link(parent: LinearLayout, label: String, url: String) {
        val t = text(parent, "↗ $label", 14f, accent)
        t.setOnClickListener {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
    }

    private fun edit(parent: LinearLayout, label: String, value: String, number: Boolean): EditText {
        text(parent, label, 12f, dim)
        val e = EditText(this)
        e.setText(value)
        e.setTextColor(fg)
        e.setSingleLine(true)
        e.inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        parent.addView(e)
        return e
    }
}
