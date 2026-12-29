package com.lingohub.android.cdn.data

import com.lingohub.android.cdn.utils.LingoHubLogLevel
import com.lingohub.android.cdn.utils.LingoHubLogger
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A release archive must never be in memory as a whole: the real client hands it over while it arrives. */
@Timeout(20, unit = TimeUnit.SECONDS)
class DownloadStreamingTest {
    private lateinit var server: HttpServer
    private val executor = Executors.newSingleThreadExecutor()
    private val sendTheRest = CountDownLatch(1)
    private val archive = ByteArray(100_000) { it.toByte() }

    @BeforeEach
    fun setup() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = executor
        server.createContext("/release.zip") { exchange ->
            exchange.sendResponseHeaders(200, archive.size.toLong())
            exchange.responseBody.use { body ->
                body.write(archive, 0, FIRST_PART)
                body.flush()
                sendTheRest.await()
                body.write(archive, FIRST_PART, archive.size - FIRST_PART)
            }
        }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        sendTheRest.countDown()
        server.stop(0)
        executor.shutdown()
        LingoHubLogger.init(LingoHubLogLevel.NONE)
    }

    @ParameterizedTest
    @EnumSource(LingoHubLogLevel::class)
    fun `a download can be read before it is complete`(logLevel: LingoHubLogLevel) = runBlocking {
        LingoHubLogger.init(logLevel)
        val address = "http://${server.address.hostString}:${server.address.port}/"

        // Returns only once the body was read, unless it is streamed: the server is still holding the rest back
        val body = Api.build(address).downloadBundle(address + "release.zip")

        body.byteStream().use { stream ->
            assertEquals(archive.first(), stream.read().toByte())
            sendTheRest.countDown()
            assertArrayEquals(archive.copyOfRange(1, archive.size), stream.readBytes())
        }
    }

    private companion object {
        const val FIRST_PART = 1_000
    }
}
