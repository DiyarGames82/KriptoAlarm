package com.kriptoalarm.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sanal simülatör (gerçek emir YOK). Arka plandaki Engine'den alarm ve fiyat alır,
 * uygulama kapalıyken de çalışır. Durum SharedPreferences'ta JSON olarak saklanır.
 *
 * Kurallar:
 *  - Alarm gelince: simülatör açıksa, coin zaten açık değilse, açık pozisyon < maxPos ise
 *    ve nakit yetiyorsa sanal AL. Alım tutarı = başlangıç bakiyesi / maxPos (sabit).
 *  - Fiyat alım fiyatından +tp% yükselirse kâr hedefi, -sl% düşerse zarar kes ile SAT.
 *    Satış, tetiklendiği andaki gerçek fiyattan sayılır.
 *  - Komisyon hem alışta hem satışta uygulanır.
 *  - Bakiye TL; fiyatlar USDT/USD, USDT/TRY kuruyla çevrilir.
 */
class Sim private constructor(private val ctx: Context) {

    companion object {
        @Volatile private var inst: Sim? = null
        private val VENUE_ORDER = listOf("Binance", "Bybit", "OKX", "Gate", "MEXC", "KuCoin", "Bitget")

        fun get(c: Context): Sim {
            val i = inst
            if (i != null) return i
            synchronized(Sim::class.java) {
                val j = inst
                if (j != null) return j
                val n = Sim(c.applicationContext)
                inst = n
                return n
            }
        }
    }

    class Pos(
        val id: Long,
        val sym: String,
        var venue: String,
        val entry: Double,
        val qty: Double,
        val costTl: Double,
        val openedAt: Long,
        var lastPx: Double,
        val manual: Boolean,
    )

    class Trade(
        val sym: String,
        val venue: String,
        val entry: Double,
        val exit: Double,
        val costTl: Double,
        val netTl: Double,
        val openedAt: Long,
        val closedAt: Long,
        val reason: String,
    )

    // ---- ayarlar
    private var startBal = 1000.0
    private var maxPos = 10
    private var tp = 10.0
    private var sl = 5.0
    private var fee = 0.15 // yüzde
    private var on = false

    // ---- durum
    private var cash = 1000.0
    private var fx = 0.0
    private var nextId = 1L
    private val pos = ArrayList<Pos>()
    private val hist = ArrayList<Trade>() // en yeni başta
    private val logs = ArrayList<String>() // en yeni başta
    private val eqT = ArrayList<Long>()
    private val eqV = ArrayList<Double>()
    private var lastEq = 0L

    /** Engine'in verdiği fiyat kaynağı: coin -> (borsa -> son fiyat), sadece taze veriler. */
    @Volatile var quotes: ((String) -> Map<String, Double>)? = null

    init {
        load()
    }

    // ------------------------------------------------------------ Engine'den gelenler

    @Synchronized
    fun setFx(v: Double?) {
        if (v != null && v.isFinite() && v > 0.0) fx = v
    }

    @Synchronized
    fun onAlert(sym: String, venue: String, price: Double, now: Long) {
        if (!on) return
        if (!(price > 0.0) || !(fx > 0.0)) {
            log("$sym alarmı geldi ama fiyat/kur yok, alınmadı")
            save()
            return
        }
        if (pos.any { it.sym == sym }) return
        if (pos.size >= maxPos) {
            log("$sym alarmı atlandı: pozisyon dolu (${pos.size}/$maxPos)")
            save()
            return
        }
        val amt = startBal / maxPos
        if (cash < amt - 1e-9) {
            log("$sym alarmı atlandı: nakit yetersiz (${tl(cash)})")
            save()
            return
        }
        val qty = amt * (1.0 - fee / 100.0) / (price * fx)
        cash -= amt
        pos.add(Pos(nextId++, sym, venue, price, qty, amt, now, price, false))
        log("AL $sym ($venue) ${px(price)}$ · ${tl(amt)} · alarm")
        save()
    }

    /** Saniyede bir çağrılır: açık pozisyonları kontrol eder, kâr hedefi / zarar kese bakar. */
    @Synchronized
    fun check(now: Long) {
        val q = quotes
        var changed = false
        if (q != null) {
            for (p in pos.toList()) {
                val m = try { q(p.sym) } catch (_: Throwable) { emptyMap<String, Double>() }
                var price = m[p.venue]
                if (price == null) {
                    // Kendi borsası sustuysa, aynı coinin fiyata en yakın (±%10) canlı kaynağına geç
                    var bestV: String? = null
                    var bestD = Double.MAX_VALUE
                    for ((v, pr) in m) {
                        val d = Math.abs(pr - p.lastPx) / p.lastPx
                        if (d <= 0.10 && d < bestD) {
                            bestD = d
                            bestV = v
                        }
                    }
                    if (bestV != null) {
                        p.venue = bestV
                        price = m[bestV]
                    }
                }
                if (price == null || !(price > 0.0)) continue
                p.lastPx = price
                if (p.manual) continue // manuel pozisyon: otomatik kâr hedefi / zarar kes yok
                val chg = (price / p.entry - 1.0) * 100.0
                if (chg >= tp) {
                    close(p, price, now, "kâr hedefi")
                    changed = true
                } else if (chg <= -sl) {
                    close(p, price, now, "zarar kes")
                    changed = true
                }
            }
        }
        if (now - lastEq >= 60_000L) {
            lastEq = now
            eqT.add(now)
            eqV.add(equity())
            while (eqT.size > 600) {
                eqT.removeAt(0)
                eqV.removeAt(0)
            }
            changed = true
        }
        if (changed) save()
    }

    // ------------------------------------------------------------ arayüzden gelenler

    @Synchronized
    fun configure(newStart: Double, newMax: Int, newTp: Double, newSl: Double, newFee: Double, restart: Boolean) {
        if (newMax in 1..100) maxPos = newMax
        if (newTp.isFinite() && newTp > 0.0) tp = newTp
        if (newSl.isFinite() && newSl > 0.0) sl = newSl
        if (newFee.isFinite() && newFee >= 0.0 && newFee < 10.0) fee = newFee
        if (restart) {
            if (newStart.isFinite() && newStart > 0.0) startBal = newStart
            resetInternal()
        }
        save()
    }

    @Synchronized
    fun setOn(v: Boolean) {
        on = v
        log(if (v) "Simülatör başlatıldı" else "Simülatör durduruldu (yeni alım yok, açık pozisyonlar izlenir)")
        save()
    }

    @Synchronized
    fun reset() {
        resetInternal()
        save()
    }

    /** Manuel sanal alım (sadece Midas coinleri). Tutar = başlangıç bakiyesi / maxPos. Dönen metin ekranda gösterilir. */
    @Synchronized
    fun manualBuy(sym: String): String {
        val s = sym.trim().uppercase()
        if (s.isEmpty() || !isMidas(s)) return "$s Midas listesinde değil"
        if (pos.any { it.sym == s }) return "$s için zaten açık pozisyon var"
        if (!(fx > 0.0)) return "USDT/TL kuru henüz alınamadı"
        val m = quoteOf(s)
        val venue = VENUE_ORDER.firstOrNull { m[it] != null } ?: m.keys.minOrNull()
            ?: return "$s için güncel fiyat yok"
        val price = m[venue] ?: return "$s için güncel fiyat yok"
        if (!(price > 0.0)) return "$s için güncel fiyat yok"
        val amt = startBal / maxPos
        if (cash < amt - 1e-9) return "Nakit yetersiz (${tl(cash)})"
        val qty = amt * (1.0 - fee / 100.0) / (price * fx)
        cash -= amt
        pos.add(Pos(nextId++, s, venue, price, qty, amt, System.currentTimeMillis(), price, true))
        log("AL $s ($venue) ${px(price)}$ · ${tl(amt)} · manuel")
        save()
        return "$s alındı · ${tl(amt)}"
    }

    /** Manuel sanal satım: o coindeki açık pozisyonu güncel fiyattan (yoksa son bilinen fiyattan) kapatır. */
    @Synchronized
    fun manualSell(sym: String): String {
        val s = sym.trim().uppercase()
        val list = pos.filter { it.sym == s }
        if (list.isEmpty()) return "$s için açık pozisyon yok"
        val m = quoteOf(s)
        val now = System.currentTimeMillis()
        for (p in list) {
            val price = m[p.venue]?.takeIf { it > 0.0 } ?: p.lastPx
            close(p, price, now, "manuel sat")
        }
        save()
        return "$s satıldı"
    }

    @Synchronized
    fun json(): String = toJson().toString()

    // ------------------------------------------------------------ iç işler

    private fun quoteOf(sym: String): Map<String, Double> {
        val q = quotes ?: return emptyMap()
        return try { q(sym) } catch (_: Throwable) { emptyMap() }
    }

    private fun isMidas(sym: String): Boolean =
        Config.midas(ctx).split(Regex("[\\s,]+")).any { it.equals(sym, ignoreCase = true) }

    private fun resetInternal() {
        cash = startBal
        nextId = 1L
        pos.clear()
        hist.clear()
        logs.clear()
        eqT.clear()
        eqV.clear()
        lastEq = 0L
        log("Simülatör sıfırlandı · bakiye ${tl(startBal)}")
    }

    private fun close(p: Pos, price: Double, now: Long, reason: String) {
        val net = p.qty * price * fx * (1.0 - fee / 100.0)
        cash += net
        pos.remove(p)
        hist.add(0, Trade(p.sym, p.venue, p.entry, price, p.costTl, net, p.openedAt, now, reason))
        while (hist.size > 300) hist.removeAt(hist.size - 1)
        val pl = net - p.costTl
        val pct = pl / p.costTl * 100.0
        log("SAT ${p.sym} (${p.venue}) ${px(price)}$ · $reason · ${sg(pl)}${tl(pl)} (${sg(pct)}${f2(pct)}%)")
    }

    private fun equity(): Double {
        var e = cash
        if (fx > 0.0) for (p in pos) e += p.qty * p.lastPx * fx
        return e
    }

    private fun log(m: String) {
        val t = SimpleDateFormat("dd.MM HH:mm:ss", Locale("tr", "TR")).format(Date())
        logs.add(0, "$t $m")
        while (logs.size > 80) logs.removeAt(logs.size - 1)
    }

    private fun f2(v: Double) = String.format(Locale.US, "%.2f", Math.abs(v))
    private fun sg(v: Double) = if (v >= 0.0) "+" else "-"
    private fun tl(v: Double) = String.format(Locale.US, "%.2f", v) + "₺"
    private fun px(v: Double) = if (v < 1.0) String.format(Locale.US, "%.6f", v) else String.format(Locale.US, "%.4f", v)

    private fun toJson(): JSONObject {
        val o = JSONObject()
        val c = JSONObject()
        c.put("startBal", startBal)
        c.put("maxPos", maxPos)
        c.put("tp", tp)
        c.put("sl", sl)
        c.put("fee", fee)
        c.put("on", on)
        o.put("cfg", c)
        o.put("cash", cash)
        o.put("fx", fx)
        o.put("nextId", nextId)
        o.put("equity", equity())
        o.put("perBuy", startBal / maxPos)

        val pa = JSONArray()
        for (p in pos) {
            val j = JSONObject()
            j.put("id", p.id)
            j.put("sym", p.sym)
            j.put("venue", p.venue)
            j.put("entry", p.entry)
            j.put("px", p.lastPx)
            j.put("qty", p.qty)
            j.put("cost", p.costTl)
            j.put("at", p.openedAt)
            j.put("manual", p.manual)
            pa.put(j)
        }
        o.put("pos", pa)

        val ha = JSONArray()
        var realized = 0.0
        var wins = 0
        for (t in hist) {
            val j = JSONObject()
            j.put("sym", t.sym)
            j.put("venue", t.venue)
            j.put("entry", t.entry)
            j.put("exit", t.exit)
            j.put("cost", t.costTl)
            j.put("net", t.netTl)
            j.put("open", t.openedAt)
            j.put("close", t.closedAt)
            j.put("why", t.reason)
            ha.put(j)
            realized += t.netTl - t.costTl
            if (t.netTl > t.costTl) wins++
        }
        o.put("hist", ha)
        o.put("realized", realized)
        o.put("wins", wins)
        o.put("closed", hist.size)

        val la = JSONArray()
        for (l in logs) la.put(l)
        o.put("log", la)

        val ea = JSONArray()
        for (i in eqT.indices) {
            val j = JSONArray()
            j.put(eqT[i])
            j.put(eqV[i])
            ea.put(j)
        }
        o.put("eq", ea)
        return o
    }

    private fun save() {
        try {
            ctx.getSharedPreferences("sim", Context.MODE_PRIVATE)
                .edit().putString("state", toJson().toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun load() {
        try {
            val s = ctx.getSharedPreferences("sim", Context.MODE_PRIVATE).getString("state", null)
            if (s == null) {
                cash = startBal
                return
            }
            val o = JSONObject(s)
            val c = o.optJSONObject("cfg")
            if (c != null) {
                startBal = c.optDouble("startBal", startBal)
                maxPos = c.optInt("maxPos", maxPos)
                tp = c.optDouble("tp", tp)
                sl = c.optDouble("sl", sl)
                fee = c.optDouble("fee", fee)
                on = c.optBoolean("on", false)
            }
            cash = o.optDouble("cash", startBal)
            fx = o.optDouble("fx", 0.0)
            nextId = o.optLong("nextId", 1L)
            val pa = o.optJSONArray("pos")
            if (pa != null) for (i in 0 until pa.length()) {
                val j = pa.getJSONObject(i)
                pos.add(
                    Pos(
                        j.getLong("id"), j.getString("sym"), j.getString("venue"),
                        j.getDouble("entry"), j.getDouble("qty"), j.getDouble("cost"),
                        j.getLong("at"), j.optDouble("px", j.getDouble("entry")),
                        j.optBoolean("manual", false),
                    )
                )
            }
            val ha = o.optJSONArray("hist")
            if (ha != null) for (i in 0 until ha.length()) {
                val j = ha.getJSONObject(i)
                hist.add(
                    Trade(
                        j.getString("sym"), j.getString("venue"), j.getDouble("entry"),
                        j.getDouble("exit"), j.getDouble("cost"), j.getDouble("net"),
                        j.getLong("open"), j.getLong("close"), j.getString("why"),
                    )
                )
            }
            val la = o.optJSONArray("log")
            if (la != null) for (i in 0 until la.length()) logs.add(la.getString(i))
            val ea = o.optJSONArray("eq")
            if (ea != null) for (i in 0 until ea.length()) {
                val j = ea.getJSONArray(i)
                eqT.add(j.getLong(0))
                eqV.add(j.getDouble(1))
            }
        } catch (_: Throwable) {
        }
    }
}
