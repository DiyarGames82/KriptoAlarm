package com.kriptoalarm.app

import android.content.Context
import android.util.JsonReader
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Arka plan motoru: Midas listesindeki coinleri Binance (WebSocket), Gate, MEXC, Bybit,
 * OKX, KuCoin, Bitget ve DexScreener'dan izler; eşik aşılınca onAlert çağırır.
 */
class Engine(
    private val ctx: Context,
    private val onAlert: (String, String, Double, Double) -> Unit, // sembol, borsa, %, dakika
    private val onStatus: (String) -> Unit,
) {
    private companion object {
        val STABLES = setOf("USDT", "USDC", "PYUSD", "FDUSD", "DAI", "TUSD")
    }

    private class DexBest(val l: Double, val sym: String, val price: Double, val chain: String)

    private val series = ConcurrentHashMap<String, Series>()
    private val sim = Sim.get(ctx)
    private val stat = ConcurrentHashMap<String, String>()
    private val lastAlert = ConcurrentHashMap<String, Long>()
    private val tried = ConcurrentHashMap<String, Long>()
    private val dex = ConcurrentHashMap<String, String>() // "zincir|adres" -> SEMBOL
    private val busy = ConcurrentHashMap<String, AtomicBoolean>()

    @Volatile private var midas: Set<String> = emptySet()
    @Volatile private var minutes = 5.0
    @Volatile private var pct = 3.0
    @Volatile private var stopped = false
    @Volatile private var gen = 0
    @Volatile private var lastBin = 0L
    @Volatile private var seedN = 0
    private var ws: WebSocket? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val wsClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val exec = ScheduledThreadPoolExecutor(3)
    private val net = Executors.newCachedThreadPool()

    // ---------------------------------------------------------------- yaşam döngüsü

    fun start() {
        reloadConfig()
        loadDex()
        sim.quotes = { sym -> quotes(sym) }
        connectBinance()
        fast(1000, 1000) { tick() }
        fast(5000, 5000) { reloadConfig() }
        fast(15000, 15000) { watchdog() }
        fast(30000, 30000) { onStatus(statusText()) }
        for (n in listOf("Gate", "MEXC", "Bybit", "OKX", "KuCoin", "Bitget")) {
            every(0, 8000, "cex-$n") { pollSource(n) }
        }
        every(10000, 10000, "seed") {
            val dead = System.currentTimeMillis() - lastBin > 30000
            seedN++
            if (dead || seedN % 6 == 0) seedBinance()
        }
        every(5000, 10000, "dex") { pollDex() }
        every(0, 30000, "fx") {
            val j = JSONObject(get("https://api.binance.com/api/v3/ticker/price?symbol=USDTTRY"))
            sim.setFx(j.optString("price").toDoubleOrNull())
        }
        every(20000, 600000, "resolve") { resolveDex() }
    }

    fun stop() {
        stopped = true
        sim.quotes = null
        try { ws?.cancel() } catch (_: Throwable) {}
        exec.shutdownNow()
        net.shutdownNow()
    }

    fun reloadConfig() {
        midas = Config.midas(ctx).split(Regex("[\\s,]+"))
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() && it !in STABLES }
            .toSet()
        minutes = Config.minutes(ctx)
        pct = Config.pct(ctx)
    }

    private fun fast(initialMs: Long, periodMs: Long, f: () -> Unit) {
        exec.scheduleWithFixedDelay(
            Runnable { try { f() } catch (_: Throwable) {} },
            initialMs, periodMs, TimeUnit.MILLISECONDS
        )
    }

    private fun every(initialMs: Long, periodMs: Long, name: String, f: () -> Unit) {
        exec.scheduleWithFixedDelay(Runnable {
            val flag = busy.getOrPut(name) { AtomicBoolean(false) }
            if (flag.compareAndSet(false, true)) {
                net.execute {
                    try { f() } catch (_: Throwable) {} finally { flag.set(false) }
                }
            }
        }, initialMs, periodMs, TimeUnit.MILLISECONDS)
    }

    // ---------------------------------------------------------------- alarm

    private fun tick() {
        val now = System.currentTimeMillis()
        val th = pct
        val wm = (minutes * 60_000.0).toLong()
        // coin -> (borsa, seri)
        val byCoin = HashMap<String, MutableList<Pair<String, Series>>>()
        for ((k, s) in series) {
            val i = k.indexOf('|')
            if (i <= 0) continue
            if (now - s.lastT > 120_000L) continue
            byCoin.getOrPut(k.substring(0, i)) { ArrayList() }.add(k.substring(i + 1) to s)
        }
        for ((sym, list) in byCoin) {
            // Referans fiyat: Binance varsa o, yoksa medyan. Aynı sembollü başka token
            // (fiyatı %10'dan fazla farklı) olan borsaları ele.
            val bin = list.firstOrNull { it.first == "Binance" }?.second?.last
            val ref = bin ?: list.map { it.second.last }.sorted().let { it[it.size / 2] }
            val valid = if (list.size >= 2 && ref > 0.0) {
                list.filter { kotlin.math.abs(it.second.last - ref) / ref <= 0.10 }
            } else list
            if (valid.isEmpty()) continue
            val ch = valid.mapNotNull { (ex, s) -> s.change(now, wm)?.takeIf { it.isFinite() }?.let { ex to it } }
            if (ch.isEmpty()) continue
            val top = ch.maxByOrNull { it.second } ?: continue
            if (top.second < th) continue
            // Birden fazla kaynak varsa en az ikisi yükselişi doğrulamalı (tek hatalı fiyat yetmez)
            if (ch.size >= 2 && ch.count { it.second >= th * 0.6 } < 2) continue
            val l = lastAlert[sym]
            if (l != null && now - l <= 900_000L) continue
            lastAlert[sym] = now
            val others = ch.count { it.second >= th * 0.6 } - 1
            val exTxt = if (others > 0) "${top.first} +$others borsa" else top.first
            onAlert(sym, exTxt, top.second, minutes)
            try { sim.onAlert(sym, top.first, series["$sym|${top.first}"]?.last ?: 0.0, now) } catch (_: Throwable) {}
        }
        // Sanal simülatör: açık pozisyonlarda kâr hedefi / zarar kes kontrolü
        try { sim.check(now) } catch (_: Throwable) {}
    }

    /** Bir coinin taze (son 90 sn) fiyatları: borsa -> fiyat. Simülatör kullanır. */
    private fun quotes(sym: String): Map<String, Double> {
        val now = System.currentTimeMillis()
        val pre = "$sym|"
        val out = HashMap<String, Double>()
        for ((k, s) in series) {
            if (k.startsWith(pre) && now - s.lastT <= 90_000L) out[k.substring(pre.length)] = s.last
        }
        return out
    }

    private fun statusText(): String {
        val st = stat.entries.sortedBy { it.key }.joinToString(" · ") { "${it.key} ${it.value}" }
        return "${series.size} çift izleniyor · $st"
    }

    private fun upd(key: String, price: Double, now: Long, staleOnly: Boolean = false) {
        if (!(price > 0.0)) return
        val s = series.getOrPut(key) { Series() }
        if (staleOnly && s.size > 0 && now - s.lastT < 20_000L) return
        s.add(now, price, 5000L)
    }

    // ---------------------------------------------------------------- Binance WebSocket

    @Synchronized
    private fun connectBinance() {
        if (stopped) return
        val myGen = ++gen
        try { ws?.cancel() } catch (_: Throwable) {}
        lastBin = System.currentTimeMillis()
        val req = Request.Builder().url("wss://stream.binance.com:9443/ws/!miniTicker@arr").build()
        ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (myGen != gen) return
                lastBin = System.currentTimeMillis()
                parseBinance(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (myGen == gen) reconnectLater()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (myGen == gen) reconnectLater()
            }
        })
    }

    private fun reconnectLater() {
        if (stopped) return
        try {
            exec.schedule(Runnable { try { connectBinance() } catch (_: Throwable) {} }, 3, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
    }

    private fun watchdog() {
        if (System.currentTimeMillis() - lastBin > 30_000L) connectBinance()
    }

    private fun parseBinance(text: String) {
        try {
            val now = System.currentTimeMillis()
            val set = midas
            var cnt = 0
            val r = JsonReader(StringReader(text))
            r.beginArray()
            while (r.hasNext()) {
                r.beginObject()
                var s: String? = null
                var c: String? = null
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "s" -> s = r.nextString()
                        "c" -> c = r.nextString()
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                if (s == null || c == null || !s.endsWith("USDT")) continue
                val base = s.dropLast(4)
                if (base !in set) continue
                val p = c.toDoubleOrNull() ?: continue
                upd("$base|Binance", p, now)
                cnt++
            }
            r.endArray()
            stat["Binance"] = "canlı"
        } catch (_: Throwable) {
        }
    }

    private fun seedBinance() {
        try {
            val arr = JSONArray(get("https://api.binance.com/api/v3/ticker/price"))
            val now = System.currentTimeMillis()
            val set = midas
            val wsAlive = now - lastBin < 30_000L
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val s = o.optString("symbol")
                if (!s.endsWith("USDT")) continue
                val base = s.dropLast(4)
                if (base !in set) continue
                val p = o.optString("price").toDoubleOrNull() ?: continue
                upd("$base|Binance", p, now, wsAlive)
            }
            if (!wsAlive) stat["Binance"] = "REST"
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- diğer borsalar

    private fun pollSource(n: String) {
        try {
            when (n) {
                "Gate" -> feedArray(n, JSONArray(get("https://api.gateio.ws/api/v4/spot/tickers")),
                    "currency_pair", "last", "_USDT")
                "MEXC" -> feedArray(n, JSONArray(get("https://api.mexc.com/api/v3/ticker/price")),
                    "symbol", "price", "USDT")
                "Bybit" -> feedArray(n,
                    JSONObject(get("https://api.bybit.com/v5/market/tickers?category=spot"))
                        .getJSONObject("result").getJSONArray("list"),
                    "symbol", "lastPrice", "USDT")
                "OKX" -> feedArray(n,
                    JSONObject(get("https://www.okx.com/api/v5/market/tickers?instType=SPOT"))
                        .getJSONArray("data"),
                    "instId", "last", "-USDT")
                "KuCoin" -> feedArray(n,
                    JSONObject(get("https://api.kucoin.com/api/v1/market/allTickers"))
                        .getJSONObject("data").getJSONArray("ticker"),
                    "symbol", "last", "-USDT")
                "Bitget" -> feedArray(n,
                    JSONObject(get("https://api.bitget.com/api/v2/spot/market/tickers"))
                        .getJSONArray("data"),
                    "symbol", "lastPr", "USDT")
            }
        } catch (_: Throwable) {
            stat[n] = "hata"
        }
    }

    private fun feedArray(ex: String, arr: JSONArray, symKey: String, pxKey: String, suffix: String) {
        val now = System.currentTimeMillis()
        val set = midas
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sy = o.optString(symKey)
            if (!sy.endsWith(suffix)) continue
            val base = sy.removeSuffix(suffix).uppercase()
            if (base !in set) continue
            val p = o.optString(pxKey).toDoubleOrNull() ?: continue
            upd("$base|$ex", p, now)
        }
        stat[ex] = "ok"
    }

    // ---------------------------------------------------------------- DEX (DexScreener)

    private fun loadDex() {
        for (line in Config.dexLines(ctx)) {
            val p = line.split("|")
            if (p.size >= 3) dex["${p[0]}|${p[1]}"] = p[2]
        }
    }

    private fun persistDex() {
        Config.saveDex(ctx, dex.entries.joinToString("\n") { "${it.key}|${it.value}" })
    }

    private fun resolveDex() {
        val set = midas
        val present = HashSet<String>()
        for (k in series.keys) {
            if (!k.contains("|DEX")) present.add(k.substringBefore('|'))
        }
        val have = dex.values.toSet()
        val now = System.currentTimeMillis()
        val alias = mapOf("AKE" to "AKEDO")
        val names = LinkedHashSet<String>()
        if (!Config.seeded(ctx)) {
            names.addAll(listOf("ZEUS", "elizaOS", "BELIEVE", "AKEDO", "RITUAL"))
        }
        for (s in set) {
            if (s.length < 2 || s in present || s in have) continue
            val t = tried[s]
            if (t != null && now - t < 600_000L) continue
            tried[s] = now
            names.add(alias[s] ?: s)
        }
        var changed = false
        for (nm in names) {
            if (stopped) return
            try {
                if (addByName(nm)) changed = true
            } catch (_: Throwable) {
            }
            Thread.sleep(400)
        }
        if (!Config.seeded(ctx)) Config.setSeeded(ctx)
        if (changed) persistDex()
    }

    private fun addByName(nm: String): Boolean {
        val d = JSONObject(get("https://api.dexscreener.com/latest/dex/search?q=" + URLEncoder.encode(nm, "UTF-8")))
        val pairs = d.optJSONArray("pairs") ?: return false
        var best: JSONObject? = null
        var bl = 0.0
        for (i in 0 until pairs.length()) {
            val p = pairs.optJSONObject(i) ?: continue
            val bt = p.optJSONObject("baseToken") ?: continue
            if (!bt.optString("symbol").equals(nm, ignoreCase = true)) continue
            val l = p.optJSONObject("liquidity")?.optDouble("usd", 0.0) ?: 0.0
            if (best == null || l > bl) {
                best = p
                bl = l
            }
        }
        if (best == null || bl < 5000.0) return false
        val bt = best.getJSONObject("baseToken")
        val key = best.getString("chainId") + "|" + bt.getString("address")
        return dex.putIfAbsent(key, bt.getString("symbol").uppercase()) == null
    }

    private fun pollDex() {
        if (dex.isEmpty()) return
        val by = HashMap<String, MutableList<String>>()
        for (k in dex.keys) {
            val i = k.indexOf('|')
            if (i <= 0) continue
            by.getOrPut(k.substring(0, i)) { ArrayList() }.add(k.substring(i + 1))
        }
        val best = HashMap<String, DexBest>()
        for ((chain, addrs) in by) {
            var i = 0
            while (i < addrs.size) {
                val chunk = addrs.subList(i, minOf(i + 30, addrs.size)).joinToString(",")
                i += 30
                try {
                    val arr = JSONArray(get("https://api.dexscreener.com/tokens/v1/$chain/$chunk"))
                    for (j in 0 until arr.length()) {
                        val p = arr.optJSONObject(j) ?: continue
                        val bt = p.optJSONObject("baseToken") ?: continue
                        val key = chain + "|" + bt.optString("address")
                        if (!dex.containsKey(key)) continue
                        val l = p.optJSONObject("liquidity")?.optDouble("usd", 0.0) ?: 0.0
                        if (l < 3000.0) continue
                        val price = p.optString("priceUsd").toDoubleOrNull() ?: continue
                        val cur = best[key]
                        if (cur == null || l > cur.l) {
                            best[key] = DexBest(l, bt.optString("symbol").uppercase(), price, chain)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
        val now = System.currentTimeMillis()
        for (b in best.values) upd("${b.sym}|DEX-${b.chain}", b.price, now)
        stat["DEX"] = best.size.toString()
    }

    // ---------------------------------------------------------------- HTTP

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android) KriptoAlarm")
            .build()
        val body = http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.string() ?: ""
        }
        return body
    }
}
