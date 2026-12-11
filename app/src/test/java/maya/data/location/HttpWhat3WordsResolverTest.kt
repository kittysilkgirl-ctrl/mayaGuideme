package maya.data.location

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HttpWhat3WordsResolver] verifying `X-Api-Key` header hygiene,
 * `"///"` prefix normalization, non-blocking async [Call.cancel] on timeout,
 * and graceful `null` fallback on HTTP error or malformed JSON.
 */
class HttpWhat3WordsResolverTest {

    @Test
    fun `sends X-Api-Key header excludes key from URL and normalizes triple-slash prefix`() =
        runBlocking {
            val recordedRequests = mutableListOf<Request>()
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    recordedRequests += req
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """{"words":"filled.count.soap","country":"GB"}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
                .build()

            val resolver = HttpWhat3WordsResolver(
                callFactory = client,
                ioDispatcher = Dispatchers.Unconfined
            )

            val resolved = resolver.resolveThreeWords(
                latitude = 51.7534,
                longitude = -1.2540,
                apiKey = "  w3w-secret-token-42  "
            )

            assertEquals("///filled.count.soap", resolved)
            val req = recordedRequests.single()
            assertEquals("w3w-secret-token-42", req.header("X-Api-Key"))
            assertFalse(req.url.toString().contains("w3w-secret-token-42"))
            assertEquals("51.7534,-1.254", req.url.queryParameter("coordinates"))
        }

    @Test
    fun `cancels underlying OkHttp Call without blocking when timeout expires`() = runBlocking {
        val cancelledFlag = AtomicBoolean(false)
        val executeInvoked = AtomicBoolean(false)
        val stalledClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    // Expected when Call.cancel() interrupts the async OkHttp worker
                }
                error("Unreachable: ${chain.request().url}")
            }
            .build()
        val stalledFactory = Call.Factory { request ->
            val realCall = stalledClient.newCall(request)
            StalledAsyncCall(
                delegate = realCall,
                onCancel = { cancelledFlag.set(true) },
                onBlockingExecute = { executeInvoked.set(true) }
            )
        }

        val resolver = HttpWhat3WordsResolver(
            callFactory = stalledFactory,
            ioDispatcher = Dispatchers.Default
        ).apply {
            timeoutMs = 80L
        }

        val resolved = resolver.resolveThreeWords(
            latitude = 51.7534,
            longitude = -1.2540,
            apiKey = "w3w-timeout-test"
        )

        assertNull(resolved)
        assertTrue("Expected stalled async Call.cancel() to be invoked", cancelledFlag.get())
        assertFalse("Expected non-blocking enqueue(), not execute()", executeInvoked.get())
    }

    @Test
    fun `returns null on HTTP 401 HTTP 500 or malformed JSON`() = runBlocking {
        val resolver401 = resolverReturning(code = 401, body = """{"error":{"code":"InvalidKey"}}""")
        val resolver500 = resolverReturning(code = 500, body = """{"error":"Server Error"}""")
        val resolverBadJson = resolverReturning(code = 200, body = """{"words":""")

        assertNull(resolver401.resolveThreeWords(51.7534, -1.2540, "bad-key"))
        assertNull(resolver500.resolveThreeWords(51.7534, -1.2540, "valid-key"))
        assertNull(resolverBadJson.resolveThreeWords(51.7534, -1.2540, "valid-key"))
    }

    private fun resolverReturning(code: Int, body: String): HttpWhat3WordsResolver {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Status $code")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        return HttpWhat3WordsResolver(
            callFactory = client,
            ioDispatcher = Dispatchers.Unconfined
        )
    }

    private class StalledAsyncCall(
        private val delegate: Call,
        private val onCancel: () -> Unit,
        private val onBlockingExecute: () -> Unit
    ) : Call by delegate {
        override fun execute(): Response {
            onBlockingExecute()
            error("Blocking Call.execute() must not be used")
        }

        override fun enqueue(responseCallback: Callback) {
            delegate.enqueue(responseCallback)
        }

        override fun cancel() {
            onCancel()
            delegate.cancel()
        }
    }
}
