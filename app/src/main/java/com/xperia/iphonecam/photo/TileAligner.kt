package com.xperia.iphonecam.photo

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow

/** 8-битная плоскость яркости (уровень пирамиды). */
class Plane8(val width: Int, val height: Int, val data: ByteArray) {
    fun at(x: Int, y: Int): Int =
        data[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)].toInt() and 0xFF
}

/**
 * Поле смещений альтернативного кадра относительно опорного.
 * Сетка тайлов в полном разрешении: центр тайла (tx, ty) = ((tx+0.5)·tileSizeFull, (ty+0.5)·tileSizeFull).
 * dx/dy — в пикселях полного разрешения: refPixel + (dx, dy) = тот же объект в альтернативном кадре.
 */
class AlignmentField(
    val tilesX: Int,
    val tilesY: Int,
    val tileSizeFull: Int,
    val dx: FloatArray,
    val dy: FloatArray,
) {
    fun meanMagnitude(): Float {
        var s = 0.0
        for (i in dx.indices) s += kotlin.math.sqrt((dx[i] * dx[i] + dy[i] * dy[i]).toDouble())
        return (s / dx.size.coerceAtLeast(1)).toFloat()
    }

    /** Интерлив RG (dx, dy) для загрузки в текстуру RG16F. */
    fun interleaved(): FloatArray = FloatArray(dx.size * 2) { i -> if (i % 2 == 0) dx[i / 2] else dy[i / 2] }
}

/**
 * Иерархическое тайловое выравнивание (в духе HDR+): пирамида 1/2 → 1/4 → 1/8 от полного кадра,
 * поиск SAD на каждом уровне вокруг удвоенного смещения с грубого уровня, субпиксельное уточнение
 * параболой на самом точном уровне. Чистый Kotlin — тестируется на JVM.
 */
object TileAligner {
    const val TILE = 16
    private val SEARCH_RADIUS = intArrayOf(1, 2, 4)   // L0 (1/2), L1 (1/4), L2 (1/8)

    /** LUT приведения яркости кадра с экспозицией gain (относительно опорного) к опорному. */
    fun exposureLut(gain: Float): ByteArray = ByteArray(256) { v ->
        val lin = srgbToLinear(v / 255f) / gain.coerceAtLeast(1e-3f)
        (linearToSrgb(lin.coerceIn(0f, 1f)) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
    }

    /** Пирамида яркости из плоскости Y (полное разрешение). Уровни: 1/2, 1/4, 1/8. */
    fun buildPyramid(y: ByteBuffer, width: Int, height: Int, rowStride: Int = width, lut: ByteArray? = null): List<Plane8> {
        val w0 = width / 2
        val h0 = height / 2
        val l0 = ByteArray(w0 * h0)
        val row0 = ByteArray(width)
        val row1 = ByteArray(width)
        val src = y.duplicate()
        for (yy in 0 until h0) {
            src.position(2 * yy * rowStride); src.get(row0, 0, width)
            src.position((2 * yy + 1) * rowStride); src.get(row1, 0, width)
            val o = yy * w0
            for (xx in 0 until w0) {
                val i = 2 * xx
                val sum = (row0[i].toInt() and 0xFF) + (row0[i + 1].toInt() and 0xFF) +
                    (row1[i].toInt() and 0xFF) + (row1[i + 1].toInt() and 0xFF)
                val v = (sum + 2) shr 2
                l0[o + xx] = lut?.get(v) ?: v.toByte()
            }
        }
        val levels = mutableListOf(Plane8(w0, h0, l0))
        repeat(2) { levels += downsample(levels.last()) }
        return levels
    }

    fun downsample(p: Plane8): Plane8 {
        val w = p.width / 2
        val h = p.height / 2
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val r0 = 2 * y * p.width
            val r1 = r0 + p.width
            for (x in 0 until w) {
                val i = 2 * x
                val s = (p.data[r0 + i].toInt() and 0xFF) + (p.data[r0 + i + 1].toInt() and 0xFF) +
                    (p.data[r1 + i].toInt() and 0xFF) + (p.data[r1 + i + 1].toInt() and 0xFF)
                out[y * w + x] = ((s + 2) shr 2).toByte()
            }
        }
        return Plane8(w, h, out)
    }

    /** Резкость (средний модуль градиента) — выбор опорного кадра ночной серии. */
    fun sharpness(p: Plane8): Double {
        var s = 0L
        val d = p.data
        val w = p.width
        for (y in 0 until p.height - 1) {
            val r = y * w
            for (x in 0 until w - 1) {
                val c = d[r + x].toInt() and 0xFF
                s += abs((d[r + x + 1].toInt() and 0xFF) - c) + abs((d[r + w + x].toInt() and 0xFF) - c)
            }
        }
        return s.toDouble() / ((p.width - 1).toLong() * (p.height - 1)).coerceAtLeast(1)
    }

    fun align(ref: List<Plane8>, alt: List<Plane8>): AlignmentField {
        require(ref.size == 3 && alt.size == 3)
        var prevX: IntArray? = null
        var prevY: IntArray? = null
        var prevTilesX = 0
        var prevTilesY = 0
        var tilesX = 0
        var tilesY = 0
        var offX = IntArray(0)
        var offY = IntArray(0)

        for (lvl in 2 downTo 0) {
            val r = ref[lvl]
            val a = alt[lvl]
            tilesX = (r.width + TILE - 1) / TILE
            tilesY = (r.height + TILE - 1) / TILE
            offX = IntArray(tilesX * tilesY)
            offY = IntArray(tilesX * tilesY)
            val radius = SEARCH_RADIUS[lvl]
            for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
                // Кандидаты: смещение «своего» грубого тайла и его 4 соседей (устойчивость к выбросам)
                val candidates = ArrayList<Long>(5)
                if (prevX != null && prevY != null) {
                    val cx = ((tx * TILE + TILE / 2) / 2 / TILE).coerceIn(0, prevTilesX - 1)
                    val cy = ((ty * TILE + TILE / 2) / 2 / TILE).coerceIn(0, prevTilesY - 1)
                    for ((nx, ny) in arrayOf(cx to cy, cx - 1 to cy, cx + 1 to cy, cx to cy - 1, cx to cy + 1)) {
                        if (nx !in 0 until prevTilesX || ny !in 0 until prevTilesY) continue
                        val key = pack(prevX[ny * prevTilesX + nx] * 2, prevY[ny * prevTilesX + nx] * 2)
                        if (key !in candidates) candidates += key
                    }
                } else {
                    candidates += pack(0, 0)
                }
                var best = Long.MAX_VALUE
                var bx = 0
                var by = 0
                for ((ci, key) in candidates.withIndex()) {
                    val initX = unpackX(key)
                    val initY = unpackY(key)
                    // вокруг соседних кандидатов — только ±1, вокруг основного — полный радиус
                    val rad = if (ci == 0) radius else 1
                    for (dy in -rad..rad) for (dx in -rad..rad) {
                        val cxo = initX + dx
                        val cyo = initY + dy
                        val s = sad(r, a, tx * TILE, ty * TILE, cxo, cyo, best)
                        val better = s < best || (s == best && abs(cxo) + abs(cyo) < abs(bx) + abs(by))
                        if (better) { best = s; bx = cxo; by = cyo }
                    }
                }
                offX[ty * tilesX + tx] = bx
                offY[ty * tilesX + tx] = by
            }
            prevX = offX; prevY = offY; prevTilesX = tilesX; prevTilesY = tilesY
        }

        val r0 = ref[0]
        val a0 = alt[0]

        // Подавление одиночных выбросов: медиана 3×3, если она почти так же хороша по SAD
        val mx = offX.copyOf()
        val my = offY.copyOf()
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            val xs = ArrayList<Int>(9)
            val ys = ArrayList<Int>(9)
            for (ny in ty - 1..ty + 1) for (nx in tx - 1..tx + 1) {
                if (nx !in 0 until tilesX || ny !in 0 until tilesY) continue
                xs += offX[ny * tilesX + nx]; ys += offY[ny * tilesX + nx]
            }
            xs.sort(); ys.sort()
            val medX = xs[xs.size / 2]
            val medY = ys[ys.size / 2]
            val i = ty * tilesX + tx
            if (abs(offX[i] - medX) + abs(offY[i] - medY) >= 2) {
                val cur = sad(r0, a0, tx * TILE, ty * TILE, offX[i], offY[i], Long.MAX_VALUE)
                val med = sad(r0, a0, tx * TILE, ty * TILE, medX, medY, Long.MAX_VALUE)
                if (med <= cur + cur / 8) { mx[i] = medX; my[i] = medY }
            }
        }
        offX = mx
        offY = my

        // Субпиксельное уточнение на L0 и перевод в полное разрешение (×2)
        val fx = FloatArray(tilesX * tilesY)
        val fy = FloatArray(tilesX * tilesY)
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            val i = ty * tilesX + tx
            val x0 = tx * TILE
            val y0 = ty * TILE
            val s0 = sad(r0, a0, x0, y0, offX[i], offY[i], Long.MAX_VALUE).toFloat()
            val sxm = sad(r0, a0, x0, y0, offX[i] - 1, offY[i], Long.MAX_VALUE).toFloat()
            val sxp = sad(r0, a0, x0, y0, offX[i] + 1, offY[i], Long.MAX_VALUE).toFloat()
            val sym = sad(r0, a0, x0, y0, offX[i], offY[i] - 1, Long.MAX_VALUE).toFloat()
            val syp = sad(r0, a0, x0, y0, offX[i], offY[i] + 1, Long.MAX_VALUE).toFloat()
            fx[i] = 2f * (offX[i] + parabola(sxm, s0, sxp))
            fy[i] = 2f * (offY[i] + parabola(sym, s0, syp))
        }
        return AlignmentField(tilesX, tilesY, TILE * 2, fx, fy)
    }

    private fun pack(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)
    private fun unpackX(k: Long): Int = (k shr 32).toInt()
    private fun unpackY(k: Long): Int = k.toInt()

    private fun parabola(m: Float, c: Float, p: Float): Float {
        val denom = m - 2f * c + p
        if (denom <= 1e-6f) return 0f
        return ((m - p) / (2f * denom)).coerceIn(-0.5f, 0.5f)
    }

    /** SAD тайла ref[x0..x0+T) с alt, сдвинутым на (ox, oy). Ранний выход, если хуже limit. */
    private fun sad(r: Plane8, a: Plane8, x0: Int, y0: Int, ox: Int, oy: Int, limit: Long): Long {
        val x1 = minOf(x0 + TILE, r.width)
        val y1 = minOf(y0 + TILE, r.height)
        var s = 0L
        val inside = x0 + ox >= 0 && y0 + oy >= 0 && x1 + ox <= a.width && y1 + oy <= a.height
        if (inside) {
            val rd = r.data
            val ad = a.data
            for (y in y0 until y1) {
                val ri = y * r.width
                val ai = (y + oy) * a.width + ox
                for (x in x0 until x1) {
                    s += abs((rd[ri + x].toInt() and 0xFF) - (ad[ai + x].toInt() and 0xFF))
                }
                if (s >= limit) return s
            }
        } else {
            for (y in y0 until y1) {
                for (x in x0 until x1) s += abs(r.at(x, y) - a.at(x + ox, y + oy))
                if (s >= limit) return s
            }
        }
        return s
    }

    fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

    fun linearToSrgb(l: Float): Float =
        if (l <= 0.0031308f) l * 12.92f else (1.055 * l.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
}
