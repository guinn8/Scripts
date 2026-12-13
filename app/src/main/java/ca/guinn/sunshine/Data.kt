package ca.guinn.sunshine

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

val Z: ZoneId = ZoneId.of("America/Edmonton")

object Net {
    fun get(url: String, timeoutMs: Int = 9000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "SunshineRunSheet/0.1 (personal, Android)")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code from ${URL(url).host}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}

// ---------- Resort report (xml.skibanff.com) ----------

data class Report(
    val updated: String,
    val s12: Int?, val s24: Int?, val s7: Int?, val total: Int?, val base: Int?,
    val tempNow: Double?, val tempHigh: Double?, val weather: String?,
    val liftsOpen: Int?, val liftsTotal: Int?, val runsOpen: Int?, val runsTotal: Int?,
    val notes: String?
) {
    fun isToday(): Boolean = updated.startsWith(LocalDate.now(Z).toString())
}

object ResortFeed {
    private fun tag(xml: String, name: String): String? {
        val q = Regex.escape(name)
        val m = Regex("<$q(?:\\s[^>]*)?>(.*?)</$q>", RegexOption.DOT_MATCHES_ALL).find(xml)
        if (m != null) {
            return m.groupValues[1]
                .replace("<![CDATA[", "").replace("]]>", "")
                .replace(Regex("<[^>]+>"), " ")
                .replace("&amp;", "&").replace("&nbsp;", " ")
                .replace(Regex("\\s+"), " ").trim()
        }
        val a = Regex("<$q[^>]*\\svalue=\"([^\"]*)\"").find(xml)
        return a?.groupValues?.get(1)?.trim()
    }

    private fun num(s: String?): Double? =
        s?.let { Regex("-?\\d+(\\.\\d+)?").find(it)?.value?.toDoubleOrNull() }

    fun parse(xml: String): Report {
        fun i(n: String) = num(tag(xml, n))?.toInt()
        return Report(
            updated = tag(xml, "last_updated") ?: "?",
            s12 = i("snowfall-12-hours-lower"),
            s24 = i("snowfall-24-hours-lower"),
            s7 = i("snowfall-7-days-lower"),
            total = i("snowfall-total-lower"),
            base = i("base-lower"),
            tempNow = num(tag(xml, "temp-current")),
            tempHigh = num(tag(xml, "temp-high")),
            weather = tag(xml, "weather-note"),
            liftsOpen = i("lifts-open"), liftsTotal = i("lifts-total"),
            runsOpen = i("runs-open"), runsTotal = i("runs-total"),
            notes = tag(xml, "notes")
        )
    }

    fun fetch(): Report {
        val xml = try {
            Net.get("https://xml.skibanff.com/")
        } catch (e: Exception) {
            Net.get("http://xml.skibanff.com/")
        }
        val r = parse(xml)
        if (r.total == null && r.s24 == null) throw IOException("Resort feed format changed")
        return r
    }
}

// ---------- Forecast (Open-Meteo) ----------

data class Pt(val key: String, val name: String, val lat: Double, val lon: Double, val elev: Int)

object Pts {
    val SUN = Pt("sun", "Sunshine", 51.0785, -115.7765, 2400)
    val BANFF = Pt("banff", "Banff", 51.178, -115.571, 1383)
    val CANMORE = Pt("canmore", "Canmore", 51.089, -115.359, 1310)
    val DMF = Pt("dmf", "Dead Man's Flats", 51.039, -115.272, 1300)
    val CGY = Pt("cgy", "W Calgary", 51.08, -114.25, 1200)
    val all = listOf(SUN, BANFF, CANMORE, DMF, CGY)
    val corridor = listOf(CGY, DMF, CANMORE, BANFF)
}

class Series(
    val pt: Pt, val t: LongArray,
    val snow: DoubleArray, val temp: DoubleArray, val gust: DoubleArray,
    val vis: DoubleArray, val cloud: DoubleArray, val cloudLow: DoubleArray,
    val freeze: DoubleArray, val precip: DoubleArray
) {
    fun idx(from: Long, to: Long): List<Int> = t.indices.filter { t[it] >= from && t[it] < to }
    fun sum(a: DoubleArray, from: Long, to: Long) = idx(from, to).sumOf { if (a[it].isNaN()) 0.0 else a[it] }
    fun max(a: DoubleArray, from: Long, to: Long) =
        idx(from, to).map { a[it] }.filter { !it.isNaN() }.maxOrNull()
    fun avg(a: DoubleArray, from: Long, to: Long): Double? {
        val v = idx(from, to).map { a[it] }.filter { !it.isNaN() }
        return if (v.isEmpty()) null else v.average()
    }
}

typealias Forecast = Map<String, Series>

object OpenMeteo {
    private const val VARS =
        "snowfall,temperature_2m,wind_gusts_10m,visibility,cloud_cover,cloud_cover_low,freezing_level_height,precipitation"

    fun fetch(): Forecast {
        val p = Pts.all
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=" + p.joinToString(",") { it.lat.toString() } +
            "&longitude=" + p.joinToString(",") { it.lon.toString() } +
            "&elevation=" + p.joinToString(",") { it.elev.toString() } +
            "&hourly=$VARS&timeformat=unixtime&timezone=America%2FEdmonton&past_days=1&forecast_days=4"
        val body = Net.get(url, 12000).trim()
        val arr = if (body.startsWith("[")) JSONArray(body) else JSONArray().put(JSONObject(body))
        val out = HashMap<String, Series>()
        for (k in p.indices) out[p[k].key] = parse(arr.getJSONObject(k), p[k])
        return out
    }

    private fun parse(o: JSONObject, pt: Pt): Series {
        val h = o.getJSONObject("hourly")
        val ta = h.getJSONArray("time")
        val n = ta.length()
        val t = LongArray(n) { ta.getLong(it) }
        fun arr(name: String): DoubleArray {
            if (!h.has(name)) return DoubleArray(n) { Double.NaN }
            val a = h.getJSONArray(name)
            return DoubleArray(n) { if (it >= a.length() || a.isNull(it)) Double.NaN else a.getDouble(it) }
        }
        return Series(
            pt, t, arr("snowfall"), arr("temperature_2m"), arr("wind_gusts_10m"),
            arr("visibility"), arr("cloud_cover"), arr("cloud_cover_low"),
            arr("freezing_level_height"), arr("precipitation")
        )
    }
}

// ---------- Avalanche Canada ----------

data class AvyDay(val label: String, val alp: String, val tln: String, val btl: String, val alpLevel: Int)
data class Avy(val title: String, val issued: String, val days: List<AvyDay>, val highlights: String, val url: String)

object AvCan {
    fun level(v: String): Int = when (v.lowercase(Locale.US)) {
        "low" -> 1; "moderate" -> 2; "considerable" -> 3; "high" -> 4; "extreme" -> 5; else -> 0
    }

    fun fetch(): Avy {
        val body = Net.get(
            "https://avcan-services-api.prod.avalanche.ca/forecasts/en/products/point?lat=${Pts.SUN.lat}&long=${Pts.SUN.lon}"
        ).trim()
        val o = if (body.startsWith("[")) JSONArray(body).getJSONObject(0) else JSONObject(body)
        val rep = o.optJSONObject("report") ?: JSONObject()
        val days = ArrayList<AvyDay>()
        val dr = rep.optJSONArray("dangerRatings") ?: JSONArray()
        for (i in 0 until dr.length()) {
            val d = dr.getJSONObject(i)
            val label = d.optJSONObject("date")?.optString("display") ?: "Day ${i + 1}"
            val r = d.optJSONObject("ratings") ?: JSONObject()
            fun g(k: String) = r.optJSONObject(k)?.optJSONObject("rating")?.optString("display") ?: "?"
            fun gv(k: String) = r.optJSONObject(k)?.optJSONObject("rating")?.optString("value") ?: ""
            days.add(AvyDay(label, g("alp"), g("tln"), g("btl"), level(gv("alp"))))
        }
        val hl = rep.optString("highlights", "")
            .replace(Regex("<[^>]+>"), " ").replace("&nbsp;", " ").replace("&amp;", "&")
            .replace(Regex("\\s+"), " ").trim()
        return Avy(
            title = rep.optString("title", "Avalanche forecast"),
            issued = rep.optString("dateIssued", ""),
            days = days,
            highlights = hl,
            url = o.optString("url", "https://avalanche.ca")
        )
    }
}

// ---------- 511 Alberta (needs a free developer key) ----------

data class RoadItem(val id: String, val text: String, val severe: Boolean)

object Roads {
    private const val LAT_MIN = 50.95
    private const val LAT_MAX = 51.30
    private const val LON_MIN = -115.95
    private const val LON_MAX = -114.00
    private val roadRx = Regex("(?i)(\\b(hwy|highway)\\s*0*1\\b|trans.?canada|sunshine|^\\s*1\\s*$|\\b1A\\b)")

    private fun inBox(lat: Double, lon: Double) = lat in LAT_MIN..LAT_MAX && lon in LON_MIN..LON_MAX

    fun fetch(key: String): List<RoadItem> {
        val out = ArrayList<RoadItem>()
        val ev = JSONArray(Net.get("https://511.alberta.ca/api/v2/get/event?key=$key&format=json&lang=en", 12000))
        for (i in 0 until ev.length()) {
            val e = ev.getJSONObject(i)
            val lat = e.optDouble("Latitude", 0.0)
            val lon = e.optDouble("Longitude", 0.0)
            val road = e.optString("RoadwayName", "")
            if (!inBox(lat, lon) || !roadRx.containsMatchIn(road)) continue
            val type = e.optString("EventType", "")
            val closure = e.optBoolean("IsFullClosure", false)
            val sev = e.optString("Severity", "")
            val severe = closure || type.contains("accident", true) || type.contains("closure", true) ||
                sev.equals("Major", true)
            val dir = e.optString("DirectionOfTravel", "")
            val desc = e.optString("Description", type).take(220)
            out.add(RoadItem("ev" + e.optString("ID"), "${if (closure) "CLOSED · " else ""}$road $dir: $desc", severe))
        }
        try {
            val wr = JSONArray(Net.get("https://511.alberta.ca/api/v3/get/winterroads?key=$key&format=json&lang=en", 12000))
            for (i in 0 until wr.length()) {
                val w = wr.getJSONObject(i)
                val road = w.optString("RoadwayName", "")
                if (!roadRx.containsMatchIn(road)) continue
                val poly = when (val p = w.opt("EncodedPolyline")) {
                    is JSONArray -> if (p.length() > 0) p.optString(0) else ""
                    is String -> p
                    else -> ""
                }
                val first = decodeFirst(poly) ?: continue
                if (!inBox(first.first, first.second)) continue
                val cond = w.optString("Primary Condition", "")
                if (cond.isBlank() || cond.contains("Bare", true) && cond.contains("Dry", true)) continue
                val severe = cond.contains("Closed", true) || cond.contains("Not Recommended", true)
                out.add(
                    RoadItem(
                        "wr" + w.optString("Id") + cond,
                        "$road · ${w.optString("LocationDescription")}: $cond",
                        severe
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** First point of a Google encoded polyline. */
    fun decodeFirst(s: String): Pair<Double, Double>? {
        if (s.isEmpty()) return null
        var idx = 0
        fun next(): Int {
            var result = 0
            var shift = 0
            var b: Int
            do {
                if (idx >= s.length) return 0
                b = s[idx++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            return if (result and 1 != 0) (result shr 1).inv() else result shr 1
        }
        val lat = next() / 1e5
        val lon = next() / 1e5
        return lat to lon
    }
}

// ---------- Derived: risk + verdict ----------

data class Risk(val score: Double, val reasons: List<String>) {
    val label: String
        get() = when {
            score < 1.0 -> "clean"
            score < 2.5 -> "watch"
            else -> "rough"
        }
}

private val HH: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
fun hhmm(epoch: Long): String = Instant.ofEpochSecond(epoch).atZone(Z).format(HH)
fun f1(d: Double): String = if (d >= 10) d.toInt().toString() else String.format(Locale.US, "%.1f", d)

object Logic {
    fun at(day: LocalDate, h: Int): Long = day.atTime(h, 0).atZone(Z).toEpochSecond()

    fun targetDay(now: ZonedDateTime = ZonedDateTime.now(Z)): LocalDate {
        val d = now.toLocalDate()
        val wk = d.dayOfWeek.value >= 6
        if (wk && now.hour < 15) return d
        var x = d.plusDays(1)
        while (x.dayOfWeek.value < 6) x = x.plusDays(1)
        return x
    }

    private fun hourRisk(s: Series, i: Int): Pair<Double, List<String>> {
        var r = 0.0
        val why = ArrayList<String>()
        val snow = s.snow[i]
        if (!snow.isNaN() && snow >= 0.3) { r += snow * 1.5; why.add("${f1(snow)} cm/h snow") }
        val g = s.gust[i]
        if (!g.isNaN() && g >= 70) { r += 2; why.add("gusts ${g.toInt()} km/h") }
        else if (!g.isNaN() && g >= 50) { r += 1; why.add("gusts ${g.toInt()} km/h") }
        val v = s.vis[i]
        if (!v.isNaN() && v < 800) { r += 2; why.add("visibility ${v.toInt()} m") }
        val t = s.temp[i]
        val p = s.precip[i]
        if (!t.isNaN()) {
            if (t in -4.0..1.0 && !p.isNaN() && p > 0.1) { r += 1.5; why.add("wet at ${f1(t)}° (ice)") }
            else if (t < 0) {
                val prevMax = (maxOf(0, i - 8) until i).map { s.temp[it] }.filter { !it.isNaN() }.maxOrNull()
                if (prevMax != null && prevMax > 2) { r += 1.0; why.add("refreeze after ${f1(prevMax)}°") }
            }
        }
        return r to why
    }

    fun windowRisk(fc: Forecast, from: Long, to: Long): Risk {
        var best = 0.0
        var reasons = emptyList<String>()
        for (pt in Pts.corridor) {
            val s = fc[pt.key] ?: continue
            for (i in s.idx(from, to)) {
                val (r, why) = hourRisk(s, i)
                if (r > best) {
                    best = r
                    reasons = why.map { "$it · ${pt.name} ${hhmm(s.t[i])}" }
                }
            }
        }
        return Risk(best, reasons)
    }

    data class Verdict(
        val day: LocalDate, val word: String, val overnight: Double, val daySnow: Double,
        val up: Risk, val home: Risk, val line: String
    )

    fun verdict(fc: Forecast, powderCm: Int, now: ZonedDateTime = ZonedDateTime.now(Z)): Verdict {
        val day = targetDay(now)
        val sun = fc[Pts.SUN.key]!!
        val from = maxOf(now.toEpochSecond(), at(day.minusDays(1), 16))
        val overnight = sun.sum(sun.snow, from, at(day, 9))
        val daySnow = sun.sum(sun.snow, at(day, 9), at(day, 16))
        val up = windowRisk(fc, at(day, 6), at(day, 9))
        val home = windowRisk(fc, at(day, 15), at(day, 19))
        val word = when {
            overnight >= powderCm -> "POWDER"
            overnight >= 3 -> "GO · freshies"
            daySnow >= 5 -> "GO · snowing in-day"
            else -> "GO · firm/groomers"
        }
        val dn = day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.CANADA)
        val line = "$dn: $word · ~${f1(overnight)} cm overnight, ${f1(daySnow)} cm in-day · drive up ${up.label}, home ${home.label}"
        return Verdict(day, word, overnight, daySnow, up, home, line)
    }
}
