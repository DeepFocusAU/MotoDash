// NodeLogs.kt - copies the CAN node's SD card logs to the phone over Wi-Fi.
//
// CAN LOGS on Diagnostics starts the node's update mode (NodeOta), which also serves its SD logs
// (can-node/src/log_server.h). Once the node reports "ready <IP> key <code>", this lists the logs
// and downloads the ones not already on the phone, into files/canlogs/ next to the ride logs.
// Runs on a background thread; plain HTTP on the local network only.
package com.husky701.dash

import android.net.ConnectivityManager
import android.net.Network
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

object NodeLogs {
    private const val PACKED_TYPE = "application/x-husky701-packed"
    private val HEX = "0123456789ABCDEF".toByteArray()

    /**
     * Rebuilds the node's CSV from the packed form (can-node/src/log_server.cpp), byte for byte:
     *   0x80|len  delta-ms(varint)  id(2)  data(len)  -> "ms,ID,len,DATA\n" (ID as %03X)
     *   0x00  n(varint)  bytes  -> bytes + "\n"
     *   0x01  n(varint)  bytes  -> bytes
     */
    class Unpacker(private val input: java.io.InputStream, private val out: java.io.OutputStream) {
        var written = 0L
            private set
        private var prevMs = 0L
        private val line = ByteArray(64)
        private var lit = ByteArray(256)

        private fun byte(): Int {
            val b = input.read()
            if (b < 0) throw java.io.EOFException("packed log cut off")
            return b
        }

        private fun varint(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                val b = byte()
                v = v or ((b and 0x7F).toLong() shl shift)
                if (b < 0x80) return v
                shift += 7
                if (shift > 35) throw java.io.IOException("bad packed log")
            }
        }

        /** Rebuilds one line (or piece of one). False at the end. */
        fun next(): Boolean {
            val t = input.read()
            if (t < 0) return false
            if (t and 0x80 != 0) {
                val dlc = t and 0x0F
                if (dlc > 8 || t and 0x70 != 0) throw java.io.IOException("bad packed log")
                val ms = prevMs + varint()
                prevMs = ms
                val id = (byte() shl 8) or byte()
                var n = 0
                for (ch in ms.toString()) line[n++] = ch.code.toByte()
                line[n++] = ','.code.toByte()
                val idHex = Integer.toHexString(id).uppercase()
                repeat(3 - idHex.length) { line[n++] = '0'.code.toByte() }
                for (ch in idHex) line[n++] = ch.code.toByte()
                line[n++] = ','.code.toByte()
                line[n++] = ('0'.code + dlc).toByte()
                line[n++] = ','.code.toByte()
                repeat(dlc) {
                    val b = byte()
                    line[n++] = HEX[b shr 4]
                    line[n++] = HEX[b and 0x0F]
                }
                line[n++] = '\n'.code.toByte()
                out.write(line, 0, n)
                written += n
            } else if (t == 0 || t == 1) {
                val len = varint()
                if (len > 1_000_000) throw java.io.IOException("bad packed log")
                if (len > lit.size) lit = ByteArray(len.toInt())
                var got = 0
                while (got < len) {
                    val r = input.read(lit, got, len.toInt() - got)
                    if (r < 0) throw java.io.EOFException("packed log cut off")
                    got += r
                }
                out.write(lit, 0, got)
                written += got
                if (t == 0) { out.write('\n'.code); written++ }
            } else {
                throw java.io.IOException("bad packed log")
            }
            return true
        }
    }

    private const val CONNECT_MS = 8000
    private const val READ_MS = 30000

    /** One log on the node's card. */
    data class Entry(val name: String, val size: Long)

    /** "LOG00023.CSV,1234567" lines -> entries. Anything else is ignored. */
    fun parseList(text: String): List<Entry> = text.lineSequence().mapNotNull { line ->
        val parts = line.trim().split(',')
        if (parts.size != 2) return@mapNotNull null
        val name = parts[0]
        val size = parts[1].toLongOrNull() ?: return@mapNotNull null
        if (!Regex("""^LOG\d{1,8}\.CSV$""").matches(name) || size < 0) return@mapNotNull null
        Entry(name, size)
    }.toList()

    /** Logs not yet on the phone (missing, or a different size: an earlier download that stopped),
     *  newest first: the latest rides arrive first, and a later CAN LOGS picks up the rest. */
    fun missing(entries: List<Entry>, dir: File): List<Entry> =
        entries.filter { File(dir, it.name).length() != it.size }.sortedByDescending { logNumber(it.name) }

    private fun logNumber(name: String) = name.removePrefix("LOG").removeSuffix(".CSV").toLongOrNull() ?: 0L

    /**
     * The phone's network that the node's IP is on (the Wi-Fi it joined), so the request doesn't go out
     * over mobile data. Null when the phone is the hotspot: its own hotspot needs no special routing.
     */
    fun networkFor(cm: ConnectivityManager?, ip: String): Network? = runCatching {
        val target = InetAddress.getByName(ip)          // numeric: no DNS lookup
        @Suppress("DEPRECATION")
        cm?.allNetworks?.firstOrNull { n ->
            cm.getLinkProperties(n)?.linkAddresses?.any { sameSubnet(it.address, it.prefixLength, target) } == true
        }
    }.getOrNull()                                       // can't tell: let Android route it

    private fun sameSubnet(a: InetAddress, prefix: Int, b: InetAddress): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != y.size) return false
        var bits = prefix
        for (i in x.indices) {
            if (bits <= 0) return true
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((x[i].toInt() and mask) != (y[i].toInt() and mask)) return false
            bits -= 8
        }
        return true
    }

    /**
     * Downloads one log to [dir]. [packed] asks the node (firmware 1.7+) for the packed form, about 40 %
     * of the size; older firmware just sends the CSV. Returns null when it's saved, else what went wrong.
     */
    private fun downloadOne(ip: String, key: String, dir: File, net: Network?, e: Entry, packed: Boolean,
                            onBytes: (Long) -> Unit): String? {
        val part = File(dir, e.name + ".part")
        try {
            val c = open(URL("http://$ip/log?k=$key&f=${e.name}" + if (packed) "&z=1" else ""), net)
            try {
                if (c.responseCode != 200) return "node said ${c.responseCode}"
                val isPacked = c.contentType?.startsWith(PACKED_TYPE) == true
                var got = 0L
                java.io.BufferedInputStream(c.inputStream, 64 * 1024).use { input ->
                    java.io.BufferedOutputStream(part.outputStream(), 64 * 1024).use { out ->
                        var lastPct = -1L
                        val report = {
                            val step = got * 100 / e.size.coerceAtLeast(1)
                            if (step != lastPct) { lastPct = step; onBytes(got) }
                        }
                        if (isPacked) {
                            val u = Unpacker(input, out)
                            while (u.next()) { got = u.written; report() }
                            got = u.written
                        } else {
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                report()
                            }
                        }
                    }
                }
                if (got != e.size) return "stopped at ${got / 1024} of ${e.size / 1024} kB"
            } finally { c.disconnect() }
        } catch (ex: Exception) {
            return "${ex.javaClass.simpleName} ${ex.message ?: ""}".trim()
        }
        val dest = File(dir, e.name)
        dest.delete()
        return if (part.renameTo(dest)) null else "couldn't save it"
    }

    private fun open(url: URL, net: Network?): HttpURLConnection =
        ((net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection).apply {
            connectTimeout = CONNECT_MS
            readTimeout = READ_MS
            useCaches = false
        }

    /**
     * Lists the node's logs and downloads the missing ones into [dir]. [progress] gets short status
     * texts as it goes. Returns the final status, "done: ..." or "failed: ...".
     */
    fun fetch(ip: String, key: String, dir: File, net: Network?, progress: (String) -> Unit): String {
        try {
            dir.mkdirs()
            progress("listing logs on the node")
            val list = open(URL("http://$ip/logs?k=$key"), net)
            val entries = try {
                if (list.responseCode != 200) return "failed: node said ${list.responseCode} ${list.responseMessage ?: ""}".trim()
                parseList(list.inputStream.bufferedReader().readText())
            } finally { list.disconnect() }
            val todo = missing(entries, dir)
            if (todo.isEmpty()) return "done: all ${entries.size} logs already on the phone"

            val total = todo.sumOf { it.size }.coerceAtLeast(1)
            var doneBytes = 0L
            for ((i, e) in todo.withIndex()) {
                // a dropped transfer is tried again from the start, up to 3 times
                var error: String? = null
                for (attempt in 1..3) {
                    // the last try asks for the plain CSV, in case the packed form is the problem
                    error = downloadOne(ip, key, dir, net, e, packed = attempt < 3) { got ->
                        val pct = ((doneBytes + got) * 100 / total).toInt()
                        progress("log ${i + 1}/${todo.size} ${e.name}  $pct%" + if (attempt > 1) "  (try $attempt)" else "")
                    }
                    if (error == null) break
                    progress("log ${i + 1}/${todo.size} ${e.name}: $error, retrying")
                    Thread.sleep(2000)
                }
                if (error != null) return "failed: ${e.name}: $error"
                doneBytes += e.size
            }
            return "done: ${todo.size} new (${total / (1024 * 1024)} MB), ${entries.size - todo.size} already on the phone"
        } catch (e: Exception) {
            return "failed: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
        }
    }
}
