package com.lightningkite.lightningserver.benchmark

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val HOST = "127.0.0.1"

/** One kind of load: what each connection does, and how many connections do it at once. */
private class Scenario(
    val name: String,
    val description: String,
    val connections: Int,
    /** Checks, with an ordinary HTTP client, that the server answers this scenario correctly. */
    val verify: (port: Int) -> Unit,
    val open: (port: Int) -> Session,
)

private class HttpSession(private val port: Int, private val request: ByteArray) : Session {
    private var connection: HttpConnection? = HttpConnection(HOST, port)

    override fun roundTrip(): Boolean {
        val current = connection ?: HttpConnection(HOST, port).also { connection = it }
        val status = current.exchange(request)
        if (current.closing) {
            current.close()
            connection = null
        }
        return status == 200
    }

    override fun close() {
        connection?.close()
    }
}

private class WebSocketSession(port: Int, path: String, private val frame: ByteArray) : Session {
    private val connection = WebSocketConnection(HOST, port, path)

    override fun roundTrip(): Boolean {
        connection.exchange(frame)
        return true
    }

    override fun close() = connection.close()
}

private fun request(port: Int, method: String, path: String, contentType: String? = null, body: ByteArray? = null): ByteArray {
    val head = buildString {
        append("$method $path HTTP/1.1\r\nHost: $HOST:$port\r\nAccept: */*\r\n")
        if (body != null) append("Content-Type: $contentType\r\nContent-Length: ${body.size}\r\n")
        append("\r\n")
    }.toByteArray(Charsets.ISO_8859_1)
    return if (body == null) head else head + body
}

/** Makes one request with the JDK's own client. Returns the status and the whole body. */
private fun fetch(port: Int, method: String, path: String, contentType: String? = null, body: ByteArray? = null): Pair<Int, ByteArray> {
    val connection = URI.create("http://$HOST:$port$path").toURL().openConnection() as HttpURLConnection
    connection.requestMethod = method
    connection.connectTimeout = 5_000
    connection.readTimeout = 30_000
    if (body != null) {
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", contentType)
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
    }
    val status = connection.responseCode
    val stream = if (status < 400) connection.inputStream else connection.errorStream
    return status to (stream?.use { it.readBytes() } ?: ByteArray(0))
}

private fun expect(condition: Boolean, message: () -> String) {
    if (!condition) throw IOException(message())
}

private val payload = ByteArray(PAYLOAD_BYTES) { it.toByte() }

private const val ORDER_JSON =
    """{"id":1042,"customer":"Ada Lovelace","lines":[{"sku":"KB-104","quantity":2,"unitPrice":49.5},""" +
            """{"sku":"MS-220","quantity":1,"unitPrice":24.0},{"sku":"CB-USB-C","quantity":3,"unitPrice":7.25}],""" +
            """"note":"Leave at the front desk"}"""

private fun plain(connections: Int) = Scenario(
    name = "plain-$connections",
    description = "GET of a 13-byte text response, $connections connection${if (connections == 1) "" else "s"}",
    connections = connections,
    verify = { port ->
        val (status, body) = fetch(port, "GET", "/plain")
        expect(status == 200 && String(body) == "Hello, world!") { "GET /plain gave $status '${String(body).take(80)}'" }
    },
    open = { port -> HttpSession(port, request(port, "GET", "/plain")) },
)

private fun download(name: String, path: String, what: String) = Scenario(
    name = "$name-16",
    description = "GET of a 1 MiB response $what, 16 connections",
    connections = 16,
    verify = { port ->
        val (status, body) = fetch(port, "GET", path)
        expect(status == 200 && body.contentEquals(payload)) { "GET $path gave $status and ${body.size} bytes" }
    },
    open = { port -> HttpSession(port, request(port, "GET", path)) },
)

private val scenarios = listOf(
    plain(1),
    plain(64),
    plain(512),
    Scenario(
        name = "json-64",
        description = "POST to a typed endpoint, ${ORDER_JSON.length}-byte JSON in and a small JSON out, 64 connections",
        connections = 64,
        verify = { port ->
            val (status, body) = fetch(port, "POST", "/json", "application/json", ORDER_JSON.toByteArray())
            expect(status == 200 && String(body).contains("\"lineCount\":3")) { "POST /json gave $status '${String(body).take(120)}'" }
        },
        open = { port -> HttpSession(port, request(port, "POST", "/json", "application/json", ORDER_JSON.toByteArray())) },
    ),
    Scenario(
        name = "upload-16",
        description = "POST of a 1 MiB body the handler reads as it arrives, 16 connections",
        connections = 16,
        verify = { port ->
            val (status, body) = fetch(port, "POST", "/upload", "application/octet-stream", payload)
            expect(status == 200 && String(body) == PAYLOAD_BYTES.toString()) { "POST /upload gave $status '${String(body).take(80)}'" }
        },
        open = { port -> HttpSession(port, request(port, "POST", "/upload", "application/octet-stream", payload)) },
    ),
    download("download", "/download", "held in memory"),
    download("stream", "/stream", "written by suspending code in 64 KiB pieces, length unknown"),
    download("source", "/source", "read from a blocking source"),
    Scenario(
        name = "ws-echo-64",
        description = "WebSocket echo of a 32-byte text message, 64 sockets",
        connections = 64,
        verify = { port -> WebSocketSession(port, "/echo", WebSocketConnection.textFrame(ByteArray(32) { 'x'.code.toByte() })).use { it.roundTrip() } },
        open = { port -> WebSocketSession(port, "/echo", WebSocketConnection.textFrame(ByteArray(32) { 'x'.code.toByte() })) },
    ),
)

/** A server running one engine in a process of its own. */
private class ServerProcess(
    val engine: String,
    val port: Int,
    cpus: String?,
    jvmArgs: List<String>,
    serverArgs: List<String>,
    log: File,
) : AutoCloseable {
    private val process: Process = ProcessBuilder(
        buildList {
            if (cpus != null) addAll(listOf("taskset", "-c", cpus))
            add(System.getProperty("java.home") + "/bin/java")
            addAll(jvmArgs)
            addAll(listOf("-cp", System.getProperty("java.class.path")))
            add(BenchmarkServerMain::class.java.name)
            add(engine)
            add(port.toString())
            addAll(serverArgs)
        }
    ).redirectErrorStream(true).redirectOutput(log).start()

    fun awaitReady(timeout: Duration) {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) throw IOException("The $engine server exited with code ${process.exitValue()}")
            if (runCatching { fetch(port, "GET", "/plain").first == 200 }.getOrDefault(false)) return
            Thread.sleep(100)
        }
        throw IOException("The $engine server was not serving after $timeout")
    }

    /** The processor time the server has used so far, in seconds. */
    fun cpuSeconds(): Double {
        val stat = File("/proc/${process.pid()}/stat").takeIf { it.canRead() }?.readText() ?: return Double.NaN
        // The fields after the command, which is in parentheses and may hold spaces, start at the third.
        val fields = stat.substringAfterLast(')').trim().split(' ')
        return (fields[11].toLong() + fields[12].toLong()) / clockTicksPerSecond
    }

    /** The most memory the server has had resident, in MiB. */
    fun peakResidentMiB(): Long? =
        File("/proc/${process.pid()}/status").takeIf { it.canRead() }?.readLines()
            ?.firstOrNull { it.startsWith("VmHWM:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.div(1024)

    override fun close() {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor()
        }
    }

    private companion object {
        val clockTicksPerSecond: Double = runCatching {
            ProcessBuilder("getconf", "CLK_TCK").start().inputStream.bufferedReader().readText().trim().toDouble()
        }.getOrDefault(100.0)
    }
}

/** What one scenario measured against one engine in one round. */
private class Result(
    val round: Int,
    val engine: String,
    val scenario: Scenario,
    val measurement: Measurement?,
    val serverCores: Double,
    val failure: String?,
) {
    val perSecond: Double get() = measurement?.let { it.requests / it.seconds } ?: 0.0
    fun millis(fraction: Double): Double = (measurement?.latency?.percentile(fraction) ?: 0) / 1e6
}

private fun freePort(): Int = ServerSocket(0).use { it.localPort }

private fun usage(): Nothing {
    println(
        """
        Compares the standalone engines under load. Arguments are name=value:
          engines=ktor,netty,jdk     the engines to measure
          scenarios=a,b              the scenarios to run (default: all of ${scenarios.joinToString(",") { it.name }})
          rounds=3                   how many times each engine is started and measured
          warmup=4                   seconds of load before each measurement
          measure=8                  seconds each measurement lasts
          serverCpus=0-7             the processors the servers are confined to (needs taskset)
          clientCpus=8-15            the processors the load generator is confined to (needs taskset)
          serverJvm=-Xms2g,-Xmx2g    JVM arguments for the servers
          serverArgs=nettyWorkers=4  arguments for the servers; see BenchmarkServerMain
          out=engine-benchmark/build/results   where the results are written
        """.trimIndent()
    )
    exitProcess(2)
}

fun main(args: Array<String>) {
    val options = args.associate {
        if (!it.contains('=')) usage()
        it.substringBefore('=') to it.substringAfter('=')
    }
    val known = setOf("engines", "scenarios", "rounds", "warmup", "measure", "serverCpus", "clientCpus", "serverJvm", "serverArgs", "out")
    if (!known.containsAll(options.keys)) usage()
    val engines = (options["engines"] ?: "ktor,netty,jdk").split(',')
    val chosen = options["scenarios"]?.split(',')?.map { name -> scenarios.firstOrNull { it.name == name } ?: usage() } ?: scenarios
    val rounds = options["rounds"]?.toInt() ?: 3
    val warmUp = (options["warmup"]?.toInt() ?: 4).seconds
    val measure = (options["measure"]?.toInt() ?: 8).seconds
    val serverCpus = options["serverCpus"]
    val clientCpus = options["clientCpus"]
    val serverJvm = (options["serverJvm"] ?: "-Xms2g,-Xmx2g").split(',').filter { it.isNotBlank() }
    val serverArgs = options["serverArgs"]?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
    val out = File(options["out"] ?: "engine-benchmark/build/results").apply { mkdirs() }
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))

    if (clientCpus != null) {
        // Threads started from here on inherit the processors given to the ones there are now.
        val exit = ProcessBuilder("taskset", "-a", "-cp", clientCpus, ProcessHandle.current().pid().toString())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        if (exit != 0) error("taskset could not confine the load generator to $clientCpus")
    }

    val report = StringBuilder()
    fun say(line: String = "") {
        println(line)
        report.appendLine(line)
    }
    say("Engine benchmark, $stamp")
    say("Java ${System.getProperty("java.version")}, ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    say("Servers: ${serverCpus?.let { "processors $it" } ?: "any processor"}, JVM arguments ${serverJvm.joinToString(" ")}" + if (serverArgs.isEmpty()) "" else ", ${serverArgs.joinToString(" ")}")
    say("Load generator: ${clientCpus?.let { "processors $it" } ?: "any processor"}")
    say("$rounds rounds; each scenario is $warmUp of load, then $measure measured")
    say()

    val results = mutableListOf<Result>()
    for (round in 1..rounds) {
        // Each round starts with a different engine, so none always runs first or last.
        val order = engines.indices.map { engines[(it + round - 1) % engines.size] }
        for (engine in order) {
            val port = freePort()
            val log = File(out, "server-$stamp-$engine-$round.log")
            ServerProcess(engine, port, serverCpus, serverJvm, serverArgs, log).use { server ->
                server.awaitReady(60.seconds)
                for (scenario in chosen) {
                    var cpuBefore = 0.0
                    var cpuAfter = 0.0
                    val result = try {
                        scenario.verify(port)
                        val measurement = generateLoad(
                            connections = scenario.connections,
                            warmUp = warmUp,
                            measure = measure,
                            openSession = { scenario.open(port) },
                            onMeasureStart = { cpuBefore = server.cpuSeconds() },
                            onMeasureEnd = { cpuAfter = server.cpuSeconds() },
                        )
                        Result(round, engine, scenario, measurement, (cpuAfter - cpuBefore) / measurement.seconds, null)
                    } catch (e: Exception) {
                        Result(round, engine, scenario, null, Double.NaN, generateSequence<Throwable>(e) { it.cause }.joinToString(": ") { it.message ?: it.javaClass.simpleName })
                    }
                    results += result
                    println(
                        if (result.failure != null) "round $round  %-6s %-12s failed: %s".format(engine, scenario.name, result.failure)
                        else "round $round  %-6s %-12s %10.0f/s  p50 %7.3f ms  p99 %7.3f ms  %5.2f cores  %d errors".format(
                            engine, scenario.name, result.perSecond, result.millis(0.5), result.millis(0.99), result.serverCores,
                            result.measurement!!.errors,
                        )
                    )
                }
                server.peakResidentMiB()?.let { println("round $round  %-6s peak resident memory %d MiB".format(engine, it)) }
            }
        }
    }

    File(out, "rounds-$stamp.csv").printWriter().use { csv ->
        csv.println("round,engine,scenario,connections,requests,errors,seconds,per_second,p50_ms,p90_ms,p99_ms,p999_ms,max_ms,server_cores,failure")
        for (r in results) {
            csv.println(
                listOf(
                    r.round, r.engine, r.scenario.name, r.scenario.connections, r.measurement?.requests ?: 0, r.measurement?.errors ?: 0,
                    "%.3f".format(r.measurement?.seconds ?: 0.0), "%.1f".format(r.perSecond), "%.4f".format(r.millis(0.5)),
                    "%.4f".format(r.millis(0.9)), "%.4f".format(r.millis(0.99)), "%.4f".format(r.millis(0.999)), "%.4f".format(r.millis(1.0)),
                    "%.3f".format(r.serverCores), r.failure?.replace(',', ';') ?: "",
                ).joinToString(",")
            )
        }
    }

    say()
    say("Each row is the round with the median throughput; the range is over all rounds.")
    for (scenario in chosen) {
        say()
        say("${scenario.name}: ${scenario.description}")
        say("%-6s %11s %23s %9s %9s %9s %9s %7s %12s %7s".format("engine", "per second", "range", "p50 ms", "p90 ms", "p99 ms", "p99.9 ms", "cores", "per core", "errors"))
        for (engine in engines) {
            val all = results.filter { it.scenario === scenario && it.engine == engine }
            val good = all.filter { it.failure == null }.sortedBy { it.perSecond }
            if (good.isEmpty()) {
                say("%-6s failed: %s".format(engine, all.firstOrNull()?.failure ?: "not run"))
                continue
            }
            val median = good[good.size / 2]
            say(
                "%-6s %11.0f %23s %9.3f %9.3f %9.3f %9.3f %7.2f %12.0f %7d".format(
                    engine, median.perSecond, "%.0f - %.0f".format(good.first().perSecond, good.last().perSecond),
                    median.millis(0.5), median.millis(0.9), median.millis(0.99), median.millis(0.999),
                    median.serverCores, median.perSecond / median.serverCores, all.sumOf { it.measurement?.errors ?: 0 },
                ) + if (good.size < all.size) "  (${all.size - good.size} round(s) failed)" else ""
            )
        }
    }
    File(out, "summary-$stamp.txt").writeText(report.toString())
    println()
    println("Written to ${File(out, "summary-$stamp.txt")} and ${File(out, "rounds-$stamp.csv")}")
    exitProcess(0)
}
