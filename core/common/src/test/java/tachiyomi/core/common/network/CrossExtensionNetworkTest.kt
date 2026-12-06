package tachiyomi.core.common.network

import eu.kanade.tachiyomi.network.UserAgentCompatibility
import eu.kanade.tachiyomi.network.interceptor.TransientHttp520RetryInterceptor
import eu.kanade.tachiyomi.network.asObservable
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import rx.Observable
import rx.observers.TestSubscriber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CrossExtensionNetworkTest {
    @Test
    fun `legacy User-Agent tracks current WebView version`() {
        val webViewUa =
            "Mozilla/5.0 (Linux; Android 16; Phone Build/A; wv) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Version/4.0 Chrome/151.0.0.0 Mobile Safari/537.36"
        val result = UserAgentCompatibility.select(UserAgentCompatibility.LEGACY_DEFAULT_USER_AGENT, webViewUa)
        assertTrue(result.contains("Chrome/151.0.0.0"))
        assertFalse(result.contains("Version/4.0"))
        assertFalse(result.contains("; wv)"))
    }

    @Test
    fun `custom User-Agent remains untouched`() {
        assertEquals("My-Custom-Agent", UserAgentCompatibility.select("My-Custom-Agent", "Chrome/151"))
    }

    @Test
    fun `WebView unavailable keeps a nonempty fallback User-Agent`() {
        assertEquals(
            UserAgentCompatibility.LEGACY_DEFAULT_USER_AGENT,
            UserAgentCompatibility.select("", ""),
        )
    }

    @Test
    fun `HTTP 520 retry is bounded to safe GET requests`() {
        assertTrue(TransientHttp520RetryInterceptor.shouldRetry("GET", 520))
        assertFalse(TransientHttp520RetryInterceptor.shouldRetry("POST", 520))
        assertFalse(TransientHttp520RetryInterceptor.shouldRetry("GET", 403))
        assertFalse(TransientHttp520RetryInterceptor.shouldRetry("GET", 200))
    }

    @Suppress("DEPRECATION")
    @Test
    fun `nested HTTP observables do not accumulate synchronous network stack frames`() {
        val calls = AtomicInteger()
        val maxDepth = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val depth = Thread.currentThread().stackTrace.count {
                    it.className.contains("OkHttpExtensionsKt") && it.methodName == "request"
                }
                maxDepth.updateAndGet { previous -> maxOf(previous, depth) }
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody())
                    .build()
            }
            .build()
        val request = Request.Builder().url("https://example.invalid/").build()

        fun fetchNext(remaining: Int): Observable<Int> =
            client.newCall(request).asObservable().flatMap { response ->
                response.close()
                if (remaining == 1) Observable.just(1) else fetchNext(remaining - 1)
            }

        assertEquals(1, fetchNext(32).timeout(15, TimeUnit.SECONDS).toBlocking().single())
        assertEquals(32, calls.get())
        assertTrue(maxDepth.get() <= 1, "Nested HTTP execution depth: ${maxDepth.get()}")
    }

    @Suppress("DEPRECATION")
    @Test
    fun `HTTP observable executes once when demand arrives`() {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody())
                    .build()
            }
            .build()
        val request = Request.Builder().url("https://example.invalid/").build()
        val subscriber = TestSubscriber<Int>(0L)

        try {
            client.newCall(request).asObservable()
                .map { response -> response.use { it.code } }
                .subscribe(subscriber)
            assertEquals(0, calls.get())
            subscriber.requestMore(1)
            subscriber.awaitTerminalEvent(5, TimeUnit.SECONDS)
            subscriber.assertNoErrors()
            subscriber.assertCompleted()
            subscriber.assertValue(200)
            assertEquals(1, calls.get())
        } finally {
            subscriber.unsubscribe()
        }
    }
}
