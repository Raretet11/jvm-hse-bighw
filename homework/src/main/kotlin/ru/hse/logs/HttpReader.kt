package ru.hse.logs

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Flow
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun readHttp(source: HttpSource, records: SourceRecords) {
    val uri = httpUri(source.url, "Источник '${source.name}'")
    val client = HttpClient.newHttpClient()
    try {
        var cursor: String? = null
        while (true) {
            val page = parsePage(fetchPage(client, cursorUri(uri, cursor), source))
            for (element in page.records) {
                records.accept { element }
            }
            if (page.done) return
            cursor = page.cursor
            delay(source.poll)
        }
    } finally {
        client.shutdownNow()
    }
}

private data class Page(val records: JsonArray, val cursor: String?, val done: Boolean)

private fun parsePage(bytes: ByteArray): Page {
    val page = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        ?: error("HTTP-страница должна быть JSON-объектом")
    val records = page["records"] as? JsonArray ?: error("HTTP-страница: records должен быть массивом")
    val done = (page["done"] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()
        ?: error("HTTP-страница: done должен быть логическим значением")
    val next = page["nextCursor"]
    val cursor = when {
        next is JsonPrimitive && next.isString -> next.content
        done && next == JsonNull -> null
        else -> error("HTTP-страница: некорректный nextCursor")
    }
    return Page(records, cursor, done)
}

private fun cursorUri(uri: URI, cursor: String?): URI {
    if (cursor == null) return uri
    val separator = when {
        uri.rawQuery == null -> "?"
        uri.rawQuery.isEmpty() -> ""
        else -> "&"
    }
    return URI.create(uri.toASCIIString() + separator + "cursor=" + URLEncoder.encode(cursor, Charsets.UTF_8))
}

private suspend fun fetchPage(client: HttpClient, uri: URI, source: HttpSource): ByteArray {
    val request = HttpRequest.newBuilder(uri).GET().build()
    var retries = 0
    while (true) {
        val error = try {
            val response = withTimeoutOrNull(source.timeout) { requestPage(client, request, source.maxResponseBytes) }
                ?: throw IOException("Тайм-аут HTTP-запроса")
            when (val status = response.statusCode()) {
                200 -> return response.body()
                429, in 500..599 -> IOException("HTTP $status")
                else -> error("HTTP $status")
            }
        } catch (failure: IOException) {
            failure
        }
        if (retries == source.attempts) throw error
        retries++
        delay(source.retryDelay)
    }
}

private suspend fun requestPage(
    client: HttpClient,
    request: HttpRequest,
    limit: Int,
): HttpResponse<ByteArray> = suspendCancellableCoroutine { continuation ->
    val body = LimitedBody(limit)
    val response = client.sendAsync(request) { info ->
        if (info.statusCode() == 200) body else LimitedBody(0, discard = true)
    }
    continuation.invokeOnCancellation {
        response.cancel(true)
        body.cancel()
    }
    response.whenComplete { value, error ->
        when (error) {
            null -> continuation.resume(value)
            is CompletionException -> continuation.resumeWithException(error.cause ?: error)
            else -> continuation.resumeWithException(error)
        }
    }
}

private class ResponseTooLarge(limit: Int) :
    IllegalStateException("HTTP-ответ превышает maxResponseBytes ($limit)")

private class LimitedBody(private val limit: Int, private val discard: Boolean = false) :
    HttpResponse.BodySubscriber<ByteArray> {
    private val result = CompletableFuture<ByteArray>()
    private val bytes = ByteArrayOutputStream()
    private var subscription: Flow.Subscription? = null
    private var cancelled = false

    override fun getBody(): CompletableFuture<ByteArray> = result

    @Synchronized
    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        when {
            cancelled -> subscription.cancel()
            discard -> {
                result.complete(ByteArray(0))
                subscription.cancel()
            }
            else -> subscription.request(1)
        }
    }

    override fun onNext(items: List<ByteBuffer>) {
        for (item in items) {
            if (item.remaining() > limit - bytes.size()) {
                result.completeExceptionally(ResponseTooLarge(limit))
                cancel()
                return
            }
            val chunk = ByteArray(item.remaining())
            item.get(chunk)
            bytes.write(chunk)
        }
        subscription?.request(1)
    }

    override fun onError(error: Throwable) {
        result.completeExceptionally(error)
    }

    override fun onComplete() {
        result.complete(bytes.toByteArray())
    }

    @Synchronized
    fun cancel() {
        cancelled = true
        subscription?.cancel()
        result.cancel(false)
    }
}
