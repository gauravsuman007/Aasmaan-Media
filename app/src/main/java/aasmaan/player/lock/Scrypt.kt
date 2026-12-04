package aasmaan.player.lock

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * scrypt with Node's default cost (N=16384, r=8, p=1), which is how the web
 * app stores its lock code. Android has no scrypt of its own.
 */
object Scrypt {
    fun derive(password: ByteArray, salt: ByteArray, length: Int = 32, n: Int = 16384, r: Int = 8, p: Int = 1): ByteArray {
        val block = 128 * r
        val b = pbkdf2(password, salt, p * block)
        val words = 32 * r
        for (i in 0 until p) {
            val x = IntArray(words) { k ->
                val at = i * block + k * 4
                (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8) or
                    ((b[at + 2].toInt() and 255) shl 16) or ((b[at + 3].toInt() and 255) shl 24)
            }
            val y = IntArray(words)
            val v = Array(n) { IntArray(words) }
            for (j in 0 until n) {
                x.copyInto(v[j])
                mix(x, y, r)
            }
            for (j in 0 until n) {
                val pick = v[x[(2 * r - 1) * 16] and (n - 1)]
                for (k in 0 until words) x[k] = x[k] xor pick[k]
                mix(x, y, r)
            }
            for (k in 0 until words) {
                val at = i * block + k * 4
                for (s in 0 until 4) b[at + s] = (x[k] ushr (8 * s)).toByte()
            }
        }
        return pbkdf2(password, b, length)
    }

    /** PBKDF2-HMAC-SHA256 with one round, which is all scrypt uses. */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArray(length)
        var index = 1
        var done = 0
        while (done < length) {
            mac.update(salt)
            mac.update(byteArrayOf((index ushr 24).toByte(), (index ushr 16).toByte(), (index ushr 8).toByte(), index.toByte()))
            val piece = mac.doFinal()
            val take = minOf(piece.size, length - done)
            piece.copyInto(out, done, 0, take)
            done += take
            index++
        }
        return out
    }

    /** scrypt's BlockMix over [b], using [y] as scratch space. */
    private fun mix(b: IntArray, y: IntArray, r: Int) {
        val t = b.copyOfRange((2 * r - 1) * 16, 2 * r * 16)
        val x = IntArray(16)
        for (i in 0 until 2 * r) {
            for (k in 0 until 16) t[k] = t[k] xor b[i * 16 + k]
            t.copyInto(x)
            repeat(4) {
                quarter(x, 0, 4, 8, 12); quarter(x, 5, 9, 13, 1); quarter(x, 10, 14, 2, 6); quarter(x, 15, 3, 7, 11)
                quarter(x, 0, 1, 2, 3); quarter(x, 5, 6, 7, 4); quarter(x, 10, 11, 8, 9); quarter(x, 15, 12, 13, 14)
            }
            for (k in 0 until 16) t[k] += x[k]
            t.copyInto(y, (i / 2 + (i % 2) * r) * 16)
        }
        y.copyInto(b)
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[b] = x[b] xor Integer.rotateLeft(x[a] + x[d], 7)
        x[c] = x[c] xor Integer.rotateLeft(x[b] + x[a], 9)
        x[d] = x[d] xor Integer.rotateLeft(x[c] + x[b], 13)
        x[a] = x[a] xor Integer.rotateLeft(x[d] + x[c], 18)
    }
}
