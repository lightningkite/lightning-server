package com.lightningkite.lightningserver.engine.awsserverless

import com.lightningkite.lightningserver.AnonType
import com.lightningkite.lightningserver.definition.ServerDefinition
import com.lightningkite.lightningserver.definition.builder.ServerBuilder
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import software.amazon.awssdk.http.SdkHttpResponse
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.apigatewaymanagementapi.model.DeleteConnectionRequest
import software.amazon.awssdk.services.apigatewaymanagementapi.model.DeleteConnectionResponse
import software.amazon.awssdk.services.dynamodb.DynamoDbAsyncClient
import software.amazon.awssdk.services.dynamodb.model.*
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Publishing to a topic with many subscribed sockets, against a fake DynamoDB that enforces BatchGetItem's limit.
 *
 * Every socket's row is a stale one, which publishing answers by closing the socket: that shows which sockets it
 * reached without needing stored state to decode.
 */
class AwsWebSocketFanOutTest {
    object SampleServer : ServerBuilder() {
        val broadcast = path.path("broadcast").topic(String.serializer())
    }

    private class FakeDynamo(val socketIds: List<String>) : DynamoDbAsyncClient {
        private val tables = HashSet<String>()

        override fun serviceName(): String = "dynamodb"
        override fun close() = Unit

        override fun describeTable(request: DescribeTableRequest): CompletableFuture<DescribeTableResponse> =
            if (request.tableName() in tables) CompletableFuture.completedFuture(
                DescribeTableResponse.builder().table { it.tableStatus(TableStatus.ACTIVE) }.build()
            )
            else CompletableFuture.failedFuture(ResourceNotFoundException.builder().build())

        override fun createTable(request: CreateTableRequest): CompletableFuture<CreateTableResponse> {
            tables += request.tableName()
            return CompletableFuture.completedFuture(CreateTableResponse.builder().build())
        }

        override fun updateTimeToLive(request: UpdateTimeToLiveRequest): CompletableFuture<UpdateTimeToLiveResponse> =
            CompletableFuture.completedFuture(UpdateTimeToLiveResponse.builder().build())

        /** The topic's subscribers, or for the reverse index one socket's subscriptions (none). */
        override fun query(request: QueryRequest): CompletableFuture<QueryResponse> {
            val items = if (request.indexName() != null) emptyList() else socketIds.map {
                mapOf("wsSocketId" to AttributeValue.fromS(it), "wsPath" to AttributeValue.fromS("/"))
            }
            return CompletableFuture.completedFuture(QueryResponse.builder().items(items).build())
        }

        override fun batchGetItem(request: BatchGetItemRequest): CompletableFuture<BatchGetItemResponse> {
            val (table, keys) = request.requestItems().entries.single()
            if (keys.keys().size > 100) return CompletableFuture.failedFuture(
                DynamoDbException.builder().message("Too many items requested for the BatchGetItem call").build()
            )
            return CompletableFuture.completedFuture(
                BatchGetItemResponse.builder().responses(mapOf(table to keys.keys())).build()
            )
        }

        override fun deleteItem(request: DeleteItemRequest): CompletableFuture<DeleteItemResponse> =
            CompletableFuture.completedFuture(DeleteItemResponse.builder().build())
    }

    private class FanOutAdapter(server: ServerDefinition, override val dynamo: DynamoDbAsyncClient) : AwsAdapter(server) {
        override val region: Region get() = Region.US_WEST_2

        override fun loadSettings() {
            with(settings) {
                settings.forEach { it.useDefault() }
                ready()
            }
        }

        val failsToClose = HashSet<String>()
        var closeTakes = Duration.ZERO
        val closeAttempts = ArrayList<String>()
        val closed = ArrayList<String>()

        override suspend fun apiGatewayWsDeleteConnection(request: DeleteConnectionRequest): DeleteConnectionResponse {
            closeAttempts += request.connectionId()
            delay(closeTakes)
            if (request.connectionId() in failsToClose) throw IllegalStateException("throttled")
            closed += request.connectionId()
            return DeleteConnectionResponse.builder().apply {
                sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build())
            }.build()
        }
    }

    private suspend fun FanOutAdapter.publish() = ws.publishHandler(
        AwsAdapterWs.WebSocketPublish(
            topic = "/broadcast",
            data = AnonType(internalSerialization.kotlinWireFormat, "hello", String.serializer()),
        )
    )

    @Test
    fun publishing_reaches_more_sockets_than_one_batch_get_allows() {
        val sockets = List(250) { "socket-$it" }
        val adapter = FanOutAdapter(SampleServer.build(), FakeDynamo(sockets))
        runBlocking { adapter.publish() }
        assertEquals(sockets, adapter.closed)
    }

    @Test
    fun a_socket_that_fails_to_close_does_not_stop_the_rest() {
        val sockets = listOf("a", "b", "c")
        val adapter = FanOutAdapter(SampleServer.build(), FakeDynamo(sockets))
        adapter.failsToClose += "a"
        runBlocking { adapter.publish() }
        assertEquals(listOf("b", "c"), adapter.closed)
    }

    // AwsAdapter cancels an invocation shortly before Lambda would kill it.
    @Test
    fun running_out_of_time_leaves_the_remaining_sockets_alone() {
        val adapter = FanOutAdapter(SampleServer.build(), FakeDynamo(List(50) { "socket-$it" }))
        adapter.closeTakes = 100.milliseconds
        assertFailsWith<TimeoutCancellationException> {
            runBlocking {
                adapter.ws.webSocketDynamo.ensureTables() // slow the first time
                withTimeout(250.milliseconds) { adapter.publish() }
            }
        }
        assertTrue(adapter.closeAttempts.size in 1..3, "sockets tried: ${adapter.closeAttempts}")
    }
}
