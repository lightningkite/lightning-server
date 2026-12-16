package com.lightningkite.lightningserver.benchmark

import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration

// The load generator: plain blocking sockets, one thread for each connection, and requests encoded
// once. It is deliberately much cheaper for each request than any of the servers, so that what
// limits a run is the server.

/**
 * A latency histogram with buckets about 6% wide, from a nanosecond to centuries. Recording is a
 * shift and an increment, so it costs nothing next to the request being timed.
 */
internal class Histogram {
    private val counts = LongArray(64 * SUB_BUCKETS)
    var total = 0L
        private set

    fun record(nanos: Long) {
        counts[indexOf(nanos.coerceAtLeast(0))]++
        total++
    }

    fun add(other: Histogram) {
        for (i in counts.indices) counts[i] += other.counts[i]
        total += other.total
    }

    /** The latency at or under which [fraction] of the recorded requests finished, in nanoseconds. */
    fun percentile(fraction: Double): Long {
        if (total == 0L) return 0
        val rank = (total * fraction).toLong().coerceIn(0, total - 1)
        var seen = 0L
        for (i in counts.indices) {
            seen += counts[i]
            if (seen > rank) return upperBoundOf(i)
        }
        return upperBoundOf(counts.lastIndex)
    }

    private companion object {
        const val SUB_BITS = 4
        const val SUB_BUCKETS = 1 shl SUB_BITS

        fun indexOf(value: Long): Int {
            if (value < SUB_BUCKETS) return value.toInt()
            val top = 63 - java.lang.Long.numberOfLeadingZeros(value)
            return (top - SUB_BITS + 1) * SUB_BUCKETS + ((value ushr (top - SUB_BITS)).toInt() and (SUB_BUCKETS - 1))
        }

        fun upperBoundOf(index: Int): Long {
            if (index < SUB_BUCKETS) return index.toLong()
            val top = index / SUB_BUCKETS + SUB_BITS - 1
            return ((SUB_BUCKETS + index % SUB_BUCKETS + 1).toLong() shl (top - SUB_BITS)) - 1
        }
    }
}

/** A connection to the server that reads through a buffer of its own. */
internal open class BufferedConnection(host: String, port: Int) : AutoCloseable {
    private val socket = Socket().apply {
        tcpNoDelay = true
        soTimeout = 30_000
        connect(InetSocketAddress(host, port), 5_000)
    }
    protected val output = socket.getOutputStream()
    private val input = socket.getInputStream()
    protected val buffer = ByteArray(64 * 1024)

    /** The unread bytes are those from [start] up to [end]. */
    protected var start = 0
    protected var end = 0

    /** Reads more into the buffer, making room first if it has to. */
    protected fun fill() {
        if (start == end) {
            start = 0
            end = 0
        } else if (end == buffer.size) {
            if (start == 0) throw IOException("More than ${buffer.size} bytes with no end in sight")
            System.arraycopy(buffer, start, buffer, 0, end - start)
            end -= start
            start = 0
        }
        val read = input.read(buffer, end, buffer.size - end)
        if (read < 0) throw EOFException("The server closed the connection")
        end += read
    }

    /** Makes sure at least [count] unread bytes are in the buffer. */
    protected fun need(count: Int) {
        while (end - start < count) fill()
    }

    /** Throws away the next [count] bytes, reading them if they have not arrived yet. */
    protected fun skip(count: Long) {
        var left = count - (end - start)
        if (left <= 0) {
            start += count.toInt()
            return
        }
        start = 0
        end = 0
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw EOFException("The server closed the connection")
            left -= read
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

/** An HTTP/1.1 keep-alive connection that sends one request at a time and reads the whole response. */
internal class HttpConnection(host: String, port: Int) : BufferedConnection(host, port) {
    /** The server said it will close the connection after the response just read. */
    var closing = false
        private set

    /** Sends [request] and reads the whole response. Returns the response's status code. */
    fun exchange(request: ByteArray): Int {
        output.write(request)
        output.flush()
        val bodyStart = readHead()
        val status = (buffer[start + 9] - ZERO) * 100 + (buffer[start + 10] - ZERO) * 10 + (buffer[start + 11] - ZERO)
        val length = headerValue(CONTENT_LENGTH, bodyStart)
        val chunked = headerValue(TRANSFER_ENCODING, bodyStart)?.contains("chunked", ignoreCase = true) == true
        closing = headerValue(CONNECTION, bodyStart)?.contains("close", ignoreCase = true) == true
        start = bodyStart
        when {
            chunked -> skipChunks()
            length != null -> skip(length.trim().toLong())
        }
        return status
    }

    /** Reads up to the blank line that ends the response head. Returns the index just past it. */
    private fun readHead(): Int {
        var from = start
        while (true) {
            var i = from
            while (i + 3 < end) {
                if (buffer[i] == CR && buffer[i + 1] == LF && buffer[i + 2] == CR && buffer[i + 3] == LF) return i + 4
                i++
            }
            val unread = end - start
            fill()
            // The last three bytes looked at may be the start of the blank line.
            from = start + (unread - 3).coerceAtLeast(0)
        }
    }

    /** The value of the header named [lowercaseName] in the head that ends at [headEnd], or null. */
    private fun headerValue(lowercaseName: ByteArray, headEnd: Int): String? {
        var line = start
        while (line < headEnd) {
            var lineEnd = line
            while (buffer[lineEnd] != CR) lineEnd++
            if (lineEnd - line > lowercaseName.size && buffer[line + lowercaseName.size] == COLON) {
                var matches = true
                for (i in lowercaseName.indices) {
                    val byte = buffer[line + i]
                    val lower = if (byte in UPPER_A..UPPER_Z) (byte + 32).toByte() else byte
                    if (lower != lowercaseName[i]) {
                        matches = false
                        break
                    }
                }
                if (matches) {
                    val valueStart = line + lowercaseName.size + 1
                    return String(buffer, valueStart, lineEnd - valueStart, Charsets.ISO_8859_1)
                }
            }
            line = lineEnd + 2
        }
        return null
    }

    private fun skipChunks() {
        while (true) {
            val size = readChunkSize()
            if (size == 0L) {
                // No trailers are expected: just the blank line that ends the body.
                need(2)
                start += 2
                return
            }
            skip(size + 2)
        }
    }

    private fun readChunkSize(): Long {
        var size = 0L
        var inExtension = false
        while (true) {
            need(1)
            val byte = buffer[start++]
            when {
                byte == CR -> {
                    need(1)
                    start++
                    return size
                }

                inExtension -> {}
                byte == SEMICOLON -> inExtension = true
                else -> size = size * 16 + Character.digit(byte.toInt(), 16)
            }
        }
    }

    private companion object {
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
        const val COLON = ':'.code.toByte()
        const val SEMICOLON = ';'.code.toByte()
        const val ZERO = '0'.code.toByte()
        const val UPPER_A = 'A'.code.toByte()
        const val UPPER_Z = 'Z'.code.toByte()
        val CONTENT_LENGTH = "content-length".toByteArray()
        val TRANSFER_ENCODING = "transfer-encoding".toByteArray()
        val CONNECTION = "connection".toByteArray()
    }
}

/** A WebSocket that sends one text message at a time and waits for the server to send one back. */
internal class WebSocketConnection(host: String, port: Int, path: String) : BufferedConnection(host, port) {
    init {
        output.write(
            ("GET $path HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray()
        )
        output.flush()
        while (true) {
            need(4)
            var headEnd = -1
            for (i in start..end - 4) {
                if (buffer[i] == CR && buffer[i + 1] == LF && buffer[i + 2] == CR && buffer[i + 3] == LF) {
                    headEnd = i + 4
                    break
                }
            }
            if (headEnd >= 0) {
                val statusLine = String(buffer, start, 12, Charsets.ISO_8859_1)
                if (!statusLine.endsWith("101")) throw IOException("The upgrade was refused: $statusLine")
                start = headEnd
                break
            }
            fill()
        }
    }

    /** Sends [frame], a whole masked frame, and reads frames until the server's message arrives. */
    fun exchange(frame: ByteArray) {
        output.write(frame)
        output.flush()
        while (true) {
            need(2)
            val opcode = buffer[start].toInt() and 0x0F
            var length = (buffer[start + 1].toInt() and 0x7F).toLong()
            start += 2
            if (length == 126L) {
                need(2)
                length = ((buffer[start].toLong() and 0xFF) shl 8) or (buffer[start + 1].toLong() and 0xFF)
                start += 2
            } else if (length == 127L) {
                need(8)
                length = 0
                repeat(8) { length = (length shl 8) or (buffer[start + it].toLong() and 0xFF) }
                start += 8
            }
            when (opcode) {
                OPCODE_PING -> {
                    // Answered, or the server would close the socket for going quiet.
                    need(length.toInt())
                    val pong = ByteArray(6 + length.toInt())
                    pong[0] = (0x80 or OPCODE_PONG).toByte()
                    pong[1] = (0x80 or length.toInt()).toByte()
                    System.arraycopy(buffer, start, pong, 6, length.toInt())
                    start += length.toInt()
                    output.write(pong)
                    output.flush()
                }

                OPCODE_CLOSE -> throw IOException("The server closed the socket")
                OPCODE_PONG -> skip(length)
                else -> {
                    skip(length)
                    return
                }
            }
        }
    }

    companion object {
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        /**
         * A whole text frame carrying [payload], masked as a client's frames must be. The mask is
         * all zeroes, which leaves the payload as it is.
         */
        fun textFrame(payload: ByteArray): ByteArray {
            require(payload.size < 126) { "Only short frames are built here" }
            val frame = ByteArray(6 + payload.size)
            frame[0] = 0x81.toByte()
            frame[1] = (0x80 or payload.size).toByte()
            System.arraycopy(payload, 0, frame, 6, payload.size)
            return frame
        }
    }
}

/** One client's side of a scenario: a connection, and how to make one round trip on it. */
internal interface Session : AutoCloseable {
    /** Makes one round trip. Returns whether the server answered as the scenario expects. */
    fun roundTrip(): Boolean
}

/** What a run measured, from when its warm-up ended to when it stopped. */
internal class Measurement(
    val requests: Long,
    val errors: Long,
    val seconds: Double,
    val latency: Histogram,
)

/**
 * Holds [connections] sessions open and has each make round trips back to back, for [warmUp] and
 * then for [measure]. Only the round trips that finish within [measure] are counted.
 *
 * @param onMeasureStart called when the warm-up ends.
 * @param onMeasureEnd called when the measured time ends, before the connections are closed.
 */
internal fun generateLoad(
    connections: Int,
    warmUp: Duration,
    measure: Duration,
    openSession: () -> Session,
    onMeasureStart: () -> Unit = {},
    onMeasureEnd: () -> Unit = {},
): Measurement {
    open class Client : Thread() {
        val latency = Histogram()
        var errors = 0L

        @Volatile
        var failure: Throwable? = null
    }

    val state = object {
        @Volatile
        var measuring = false

        @Volatile
        var stopped = false
    }
    val connected = CountDownLatch(connections)
    val go = CountDownLatch(1)
    val clients = List(connections) {
        object : Client() {
            override fun run() {
                var session: Session? = null
                try {
                    session = openSession()
                } catch (e: Throwable) {
                    failure = e
                } finally {
                    connected.countDown()
                }
                go.await()
                while (!state.stopped) {
                    try {
                        val current = session ?: openSession().also { session = it }
                        val before = System.nanoTime()
                        val ok = current.roundTrip()
                        val took = System.nanoTime() - before
                        if (state.measuring) {
                            latency.record(took)
                            if (!ok) errors++
                        }
                    } catch (e: Throwable) {
                        if (state.stopped) break
                        failure = e
                        if (state.measuring) errors++
                        runCatching { session?.close() }
                        session = null
                        // A server that is refusing connections is not hammered for it.
                        runCatching { sleep(10) }
                    }
                }
                runCatching { session?.close() }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
    connected.await()
    go.countDown()
    Thread.sleep(warmUp.inWholeMilliseconds)
    onMeasureStart()
    val began = System.nanoTime()
    state.measuring = true
    Thread.sleep(measure.inWholeMilliseconds)
    state.measuring = false
    val seconds = (System.nanoTime() - began) / 1e9
    onMeasureEnd()
    state.stopped = true
    clients.forEach { it.join(35_000) }

    val latency = Histogram()
    clients.forEach { latency.add(it.latency) }
    val errors = clients.sumOf { it.errors }
    if (latency.total == 0L) {
        clients.firstNotNullOfOrNull { it.failure }?.let { throw IOException("No round trip finished", it) }
    }
    return Measurement(requests = latency.total, errors = errors, seconds = seconds, latency = latency)
}
