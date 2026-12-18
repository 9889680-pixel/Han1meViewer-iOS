package com.yenaly.han1meviewer.shared.site.tangxin

/**
 * Pure-Kotlin primitives for the 糖心Vlog official API envelope
 * (MD5 sign, HMAC-SHA256 key derivation, AES-CBC body, gzip payload).
 * No platform crypto is available to commonMain, so these are small
 * self-contained implementations.
 */
internal object TangxinCrypto {

    // ---- hex / base64 ----

    fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            out.append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return out.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun base64Decode(text: String): ByteArray {
        val table = IntArray(128) { -1 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for (i in alphabet.indices) table[alphabet[i].code] = i
        val values = text.filter { it.code < 128 && table[it.code] >= 0 }
            .map { table[it.code] }
        val out = ArrayList<Byte>(values.size * 3 / 4 + 3)
        var i = 0
        while (i + 4 <= values.size) {
            val n = (values[i] shl 18) or (values[i + 1] shl 12) or
                (values[i + 2] shl 6) or values[i + 3]
            out.add((n ushr 16).toByte()); out.add((n ushr 8).toByte()); out.add(n.toByte())
            i += 4
        }
        when (values.size - i) {
            2 -> out.add(((values[i] shl 2) or (values[i + 1] ushr 4)).toByte())
            3 -> {
                val n = (values[i] shl 10) or (values[i + 1] shl 4) or (values[i + 2] ushr 2)
                out.add((n ushr 8).toByte()); out.add(n.toByte())
            }
        }
        return ByteArray(out.size) { out[it] }
    }

    // ---- MD5 ----

    fun md5(input: ByteArray): ByteArray {
        val s = intArrayOf(
            7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
            5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
            4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
            6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
        )
        val k = IntArray(64) { i ->
            (kotlin.math.abs(kotlin.math.sin((i + 1).toDouble())) * 4294967296.0).toLong().toInt()
        }
        val bitLen = input.size.toLong() * 8
        val padded = ArrayList<Byte>()
        input.forEach { padded.add(it) }
        padded.add(0x80.toByte())
        while (padded.size % 64 != 56) padded.add(0)
        for (i in 0 until 8) padded.add((bitLen ushr (8 * i)).toByte())

        var a0 = 0x67452301; var b0 = 0xEFCDAB89.toInt()
        var c0 = 0x98BADCFE.toInt(); var d0 = 0x10325476
        val m = IntArray(16)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                m[i] = (padded[offset + i * 4].toInt() and 0xFF) or
                    ((padded[offset + i * 4 + 1].toInt() and 0xFF) shl 8) or
                    ((padded[offset + i * 4 + 2].toInt() and 0xFF) shl 16) or
                    ((padded[offset + i * 4 + 3].toInt() and 0xFF) shl 24)
            }
            var a = a0; var b = b0; var c = c0; var d = d0
            for (i in 0 until 64) {
                val f: Int; val g: Int
                when {
                    i < 16 -> { f = (b and c) or (b.inv() and d); g = i }
                    i < 32 -> { f = (d and b) or (d.inv() and c); g = (5 * i + 1) % 16 }
                    i < 48 -> { f = b xor c xor d; g = (3 * i + 5) % 16 }
                    else -> { f = c xor (b or d.inv()); g = (7 * i) % 16 }
                }
                val tmp = d; d = c; c = b
                val sum = a + f + k[i] + m[g]
                b += (sum shl s[i]) or (sum ushr (32 - s[i]))
                a = tmp
            }
            a0 += a; b0 += b; c0 += c; d0 += d
            offset += 64
        }
        val out = ByteArray(16)
        intArrayOf(a0, b0, c0, d0).forEachIndexed { idx, v ->
            for (i in 0 until 4) out[idx * 4 + i] = (v ushr (8 * i)).toByte()
        }
        return out
    }

    // ---- SHA-256 / HMAC ----

    fun sha256(input: ByteArray): ByteArray {
        val k = intArrayOf(
            0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
            0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
            0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
            0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
            0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
            0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
            0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
            0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
            0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
            0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
            0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
            0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
        )
        var h = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        val bitLen = input.size.toLong() * 8
        val padded = ArrayList<Byte>()
        input.forEach { padded.add(it) }
        padded.add(0x80.toByte())
        while (padded.size % 64 != 56) padded.add(0)
        for (i in 7 downTo 0) padded.add((bitLen ushr (8 * i)).toByte())

        fun rotr(x: Int, n: Int) = (x ushr n) or (x shl (32 - n))
        val w = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                w[i] = ((padded[offset + i * 4].toInt() and 0xFF) shl 24) or
                    ((padded[offset + i * 4 + 1].toInt() and 0xFF) shl 16) or
                    ((padded[offset + i * 4 + 2].toInt() and 0xFF) shl 8) or
                    (padded[offset + i * 4 + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = rotr(w[i - 15], 7) xor rotr(w[i - 15], 18) xor (w[i - 15] ushr 3)
                val s1 = rotr(w[i - 2], 17) xor rotr(w[i - 2], 19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a=h[0]; var b=h[1]; var c=h[2]; var d=h[3]; var e=h[4]; var f=h[5]; var g=h[6]; var hh=h[7]
            for (i in 0 until 64) {
                val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = hh + s1 + ch + k[i] + w[i]
                val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
            }
            h = intArrayOf(h[0] + a, h[1] + b, h[2] + c, h[3] + d, h[4] + e, h[5] + f, h[6] + g, h[7] + hh)
            offset += 64
        }
        val out = ByteArray(32)
        h.forEachIndexed { idx, v ->
            for (i in 0 until 4) out[idx * 4 + i] = (v ushr (24 - 8 * i)).toByte()
        }
        return out
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val blockKey = ByteArray(64)
        val effective = if (key.size > 64) sha256(key) else key
        effective.copyInto(blockKey)
        val inner = ByteArray(64) { (blockKey[it].toInt() xor 0x36).toByte() } + message
        val outer = ByteArray(64) { (blockKey[it].toInt() xor 0x5C).toByte() } + sha256(inner)
        return sha256(outer)
    }

    // ---- AES-CBC (128/256) ----

    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        while (y != 0) {
            if (y and 1 != 0) r = r xor x
            x = if (x and 0x80 != 0) ((x shl 1) xor 0x11B) and 0xFF else x shl 1
            y = y ushr 1
        }
        return r
    }

    private val sBox: IntArray by lazy {
        IntArray(256) { i ->
            var inv = 0
            if (i != 0) {
                // brute-force multiplicative inverse in GF(2^8)
                for (j in 1..255) if (gfMul(i, j) == 1) { inv = j; break }
            }
            var s = inv
            var x = inv
            repeat(4) { x = ((x shl 1) or (x ushr 7)) and 0xFF; s = s xor x }
            (s xor 0x63) and 0xFF
        }
    }
    private val invSBox: IntArray by lazy {
        IntArray(256).also { inv -> for (i in 0..255) inv[sBox[i]] = i }
    }

    private fun expandKey(key: ByteArray): Array<IntArray> {
        val nk = key.size / 4
        val nr = nk + 6
        val w = Array(4 * (nr + 1)) { IntArray(4) }
        for (i in 0 until nk) for (j in 0 until 4) w[i][j] = key[i * 4 + j].toInt() and 0xFF
        var rcon = 1
        for (i in nk until w.size) {
            var temp = w[i - 1].copyOf()
            if (i % nk == 0) {
                temp = intArrayOf(
                    sBox[temp[1]] xor rcon, sBox[temp[2]], sBox[temp[3]], sBox[temp[0]],
                )
                rcon = gfMul(rcon, 2)
            } else if (nk > 6 && i % nk == 4) {
                temp = IntArray(4) { sBox[temp[it]] }
            }
            for (j in 0 until 4) w[i][j] = w[i - nk][j] xor temp[j]
        }
        return Array(nr + 1) { round ->
            IntArray(16) { idx -> w[round * 4 + idx / 4][idx % 4] }
        }
    }

    private fun addRoundKey(state: IntArray, roundKey: IntArray) {
        for (i in 0 until 16) state[i] = state[i] xor roundKey[i]
    }

    private fun shiftRows(state: IntArray, inverse: Boolean) {
        val copy = state.copyOf()
        for (r in 0 until 4) for (c in 0 until 4) {
            val srcCol = if (inverse) (c - r + 4) % 4 else (c + r) % 4
            state[c * 4 + r] = copy[srcCol * 4 + r]
        }
    }

    private fun mixColumns(state: IntArray, inverse: Boolean) {
        for (c in 0 until 4) {
            val a = IntArray(4) { state[c * 4 + it] }
            if (!inverse) {
                state[c * 4] = gfMul(a[0], 2) xor gfMul(a[1], 3) xor a[2] xor a[3]
                state[c * 4 + 1] = a[0] xor gfMul(a[1], 2) xor gfMul(a[2], 3) xor a[3]
                state[c * 4 + 2] = a[0] xor a[1] xor gfMul(a[2], 2) xor gfMul(a[3], 3)
                state[c * 4 + 3] = gfMul(a[0], 3) xor a[1] xor a[2] xor gfMul(a[3], 2)
            } else {
                state[c * 4] = gfMul(a[0], 14) xor gfMul(a[1], 11) xor gfMul(a[2], 13) xor gfMul(a[3], 9)
                state[c * 4 + 1] = gfMul(a[0], 9) xor gfMul(a[1], 14) xor gfMul(a[2], 11) xor gfMul(a[3], 13)
                state[c * 4 + 2] = gfMul(a[0], 13) xor gfMul(a[1], 9) xor gfMul(a[2], 14) xor gfMul(a[3], 11)
                state[c * 4 + 3] = gfMul(a[0], 11) xor gfMul(a[1], 13) xor gfMul(a[2], 9) xor gfMul(a[3], 14)
            }
        }
    }

    private fun aesBlock(input: ByteArray, offset: Int, roundKeys: Array<IntArray>, encrypt: Boolean): ByteArray {
        val nr = roundKeys.size - 1
        val state = IntArray(16) { input[offset + it].toInt() and 0xFF }
        if (encrypt) {
            addRoundKey(state, roundKeys[0])
            for (round in 1 until nr) {
                for (i in 0 until 16) state[i] = sBox[state[i]]
                shiftRows(state, false); mixColumns(state, false); addRoundKey(state, roundKeys[round])
            }
            for (i in 0 until 16) state[i] = sBox[state[i]]
            shiftRows(state, false); addRoundKey(state, roundKeys[nr])
        } else {
            addRoundKey(state, roundKeys[nr])
            for (round in nr - 1 downTo 1) {
                shiftRows(state, true)
                for (i in 0 until 16) state[i] = invSBox[state[i]]
                addRoundKey(state, roundKeys[round]); mixColumns(state, true)
            }
            shiftRows(state, true)
            for (i in 0 until 16) state[i] = invSBox[state[i]]
            addRoundKey(state, roundKeys[0])
        }
        return ByteArray(16) { state[it].toByte() }
    }

    fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val roundKeys = expandKey(key)
        val pad = 16 - (plain.size % 16)
        val padded = plain + ByteArray(pad) { pad.toByte() }
        val out = ByteArray(padded.size)
        var prev = iv
        var offset = 0
        while (offset < padded.size) {
            val block = ByteArray(16) { (padded[offset + it].toInt() xor prev[it].toInt()).toByte() }
            val encrypted = aesBlock(block, 0, roundKeys, true)
            encrypted.copyInto(out, offset)
            prev = encrypted
            offset += 16
        }
        return out
    }

    fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, cipher: ByteArray): ByteArray {
        require(cipher.size % 16 == 0 && cipher.isNotEmpty()) { "bad cipher length" }
        val roundKeys = expandKey(key)
        val out = ByteArray(cipher.size)
        var prev = iv
        var offset = 0
        while (offset < cipher.size) {
            val decrypted = aesBlock(cipher, offset, roundKeys, false)
            for (i in 0 until 16) {
                out[offset + i] = (decrypted[i].toInt() xor prev[i].toInt()).toByte()
            }
            prev = cipher.copyOfRange(offset, offset + 16)
            offset += 16
        }
        val pad = out[out.size - 1].toInt() and 0xFF
        require(pad in 1..16 && pad <= out.size) { "bad padding" }
        return out.copyOf(out.size - pad)
    }

    // ---- gzip ----

    /** Stored-block gzip: valid for the small request payloads. */
    fun gzipCompress(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        // header: magic, deflate, no flags, mtime 0, xfl 0, os 255
        out.addAll(listOf(0x1F, 0x8B, 8, 0, 0, 0, 0, 0, 0, 255).map { it.toByte() })
        var offset = 0
        do {
            val chunk = minOf(65535, data.size - offset)
            val last = offset + chunk >= data.size
            out.add(if (last) 1 else 0)
            out.add((chunk and 0xFF).toByte()); out.add((chunk ushr 8).toByte())
            val nlen = chunk.inv() and 0xFFFF
            out.add((nlen and 0xFF).toByte()); out.add((nlen ushr 8).toByte())
            for (i in 0 until chunk) out.add(data[offset + i])
            offset += chunk
        } while (offset < data.size)
        val crc = crc32(data)
        for (i in 0 until 4) out.add((crc ushr (8 * i)).toByte())
        for (i in 0 until 4) out.add((data.size ushr (8 * i)).toByte())
        return ByteArray(out.size) { out[it] }
    }

    fun gzipDecompress(data: ByteArray): ByteArray {
        require(data.size > 18 && (data[0].toInt() and 0xFF) == 0x1F && (data[1].toInt() and 0xFF) == 0x8B) {
            "not gzip"
        }
        val flg = data[3].toInt() and 0xFF
        var pos = 10
        if (flg and 0x04 != 0) { // FEXTRA
            val xlen = (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2 + xlen
        }
        if (flg and 0x08 != 0) while (data[pos++].toInt() != 0) { /* FNAME */ }
        if (flg and 0x10 != 0) while (data[pos++].toInt() != 0) { /* FCOMMENT */ }
        if (flg and 0x02 != 0) pos += 2 // FHCRC
        return inflate(data, pos)
    }

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1 }
        }
        return crc.inv()
    }

    private class BitReader(private val data: ByteArray, start: Int) {
        var pos = start
        private var bitBuffer = 0
        private var bitCount = 0
        fun bits(count: Int): Int {
            while (bitCount < count) {
                bitBuffer = bitBuffer or ((data[pos++].toInt() and 0xFF) shl bitCount)
                bitCount += 8
            }
            val value = bitBuffer and ((1 shl count) - 1)
            bitBuffer = bitBuffer ushr count
            bitCount -= count
            return value
        }
        fun alignByte() {
            val drop = bitCount % 8
            bitBuffer = bitBuffer ushr drop
            bitCount -= drop
        }
        fun byte(): Int = bits(8)
    }

    private class Huffman(lengths: IntArray) {
        private val counts = IntArray(16)
        private val symbols: IntArray
        init {
            for (len in lengths) counts[len]++
            counts[0] = 0
            val offsets = IntArray(16)
            for (i in 1 until 16) offsets[i] = offsets[i - 1] + counts[i - 1]
            symbols = IntArray(lengths.count { it > 0 })
            for (symbol in lengths.indices) {
                if (lengths[symbol] > 0) symbols[offsets[lengths[symbol]]++] = symbol
            }
        }
        fun decode(reader: BitReader): Int {
            var code = 0; var first = 0; var index = 0
            for (len in 1..15) {
                code = code or reader.bits(1)
                val count = counts[len]
                if (code - first < count) return symbols[index + (code - first)]
                index += count; first = (first + count) shl 1; code = code shl 1
            }
            error("bad huffman code")
        }
    }

    private fun inflate(data: ByteArray, start: Int): ByteArray {
        val reader = BitReader(data, start)
        val out = ArrayList<Byte>()
        val lengthBase = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
        val lengthExtra = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
        val distBase = intArrayOf(1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577)
        val distExtra = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
        while (true) {
            val last = reader.bits(1)
            when (val type = reader.bits(2)) {
                0 -> {
                    reader.alignByte()
                    val len = reader.byte() or (reader.byte() shl 8)
                    reader.byte(); reader.byte() // NLEN
                    repeat(len) { out.add(reader.byte().toByte()) }
                }
                1, 2 -> {
                    val litLengths: IntArray
                    val distLengths: IntArray
                    if (type == 1) {
                        litLengths = IntArray(288) {
                            when (it) {
                                in 0..143 -> 8
                                in 144..255 -> 9
                                in 256..279 -> 7
                                else -> 8
                            }
                        }
                        distLengths = IntArray(32) { 5 }
                    } else {
                        val hlit = reader.bits(5) + 257
                        val hdist = reader.bits(5) + 1
                        val hclen = reader.bits(4) + 4
                        val order = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
                        val codeLengths = IntArray(19)
                        for (i in 0 until hclen) codeLengths[order[i]] = reader.bits(3)
                        val codeHuffman = Huffman(codeLengths)
                        val all = IntArray(hlit + hdist)
                        var i = 0
                        while (i < all.size) {
                            when (val symbol = codeHuffman.decode(reader)) {
                                in 0..15 -> all[i++] = symbol
                                16 -> {
                                    val repeat = 3 + reader.bits(2)
                                    val prev = all[i - 1]
                                    repeat(repeat) { all[i++] = prev }
                                }
                                17 -> repeat(3 + reader.bits(3)) { all[i++] = 0 }
                                18 -> repeat(11 + reader.bits(7)) { all[i++] = 0 }
                                else -> error("bad code length symbol")
                            }
                        }
                        litLengths = all.copyOfRange(0, hlit)
                        distLengths = all.copyOfRange(hlit, all.size)
                    }
                    val litHuffman = Huffman(litLengths)
                    val distHuffman = Huffman(distLengths)
                    while (true) {
                        val symbol = litHuffman.decode(reader)
                        when {
                            symbol < 256 -> out.add(symbol.toByte())
                            symbol == 256 -> break
                            else -> {
                                val idx = symbol - 257
                                val length = lengthBase[idx] + reader.bits(lengthExtra[idx])
                                val distSymbol = distHuffman.decode(reader)
                                val dist = distBase[distSymbol] + reader.bits(distExtra[distSymbol])
                                var from = out.size - dist
                                repeat(length) { out.add(out[from++]) }
                            }
                        }
                    }
                }
                else -> error("bad deflate block type")
            }
            if (last == 1) break
        }
        return ByteArray(out.size) { out[it] }
    }
}
