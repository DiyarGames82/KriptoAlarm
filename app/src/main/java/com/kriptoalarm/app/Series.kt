package com.kriptoalarm.app

/** Bir coin/borsa çifti için fiyat geçmişi (en fazla ~61 dk, 5 sn aralıkla). */
class Series {
    private val cap = 800
    private val t = LongArray(cap)
    private val p = DoubleArray(cap)
    private var head = 0

    var size = 0
        private set

    @Volatile
    var last = 0.0
        private set

    @Volatile
    var lastT = 0L
        private set

    @Synchronized
    fun add(now: Long, price: Double, minGapMs: Long) {
        last = price
        lastT = now
        if (size > 0) {
            val li = (head + size - 1) % cap
            if (now - t[li] < minGapMs) {
                p[li] = price
                return
            }
        }
        if (size == cap) {
            head = (head + 1) % cap
            size--
        }
        val idx = (head + size) % cap
        t[idx] = now
        p[idx] = price
        size++
        val cut = now - 61 * 60_000L
        while (size > 0 && t[head] < cut) {
            head = (head + 1) % cap
            size--
        }
    }

    /** Sayfadaki chg() ile aynı mantık: pencere başındaki fiyata göre % değişim. */
    @Synchronized
    fun change(now: Long, windowMs: Long): Double? {
        if (size < 2) return null
        if (now - lastT > 120_000L) return null // veri bayat
        if (now - t[head] < windowMs * 0.9) return null // pencere dolmadan ölçme
        var b = p[head]
        for (i in 0 until size) {
            val idx = (head + i) % cap
            if (t[idx] >= now - windowMs) {
                b = p[idx]
                break
            }
        }
        if (b <= 0.0) return null
        return (last - b) / b * 100.0
    }
}
