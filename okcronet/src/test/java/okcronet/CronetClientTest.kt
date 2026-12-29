package okcronet

import okcronet.download.FakeRequest
import okcronet.download.TestEngine
import okcronet.http.CookieJar
import okcronet.http.Request
import org.chromium.net.CronetEngine
import org.chromium.net.RequestFinishedInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class CronetClientTest {
    private val engine = TestEngine { FakeRequest(it, byteArrayOf(1)) }

    @Test
    fun newBuilderCopiesSettingsAndKeepsListsIndependent() {
        val listener = object : RequestFinishedInfo.Listener({ it.run() }) {
            override fun onRequestFinished(requestInfo: RequestFinishedInfo) = Unit
        }
        val first = Interceptor { it.proceed(it.request()) }
        val second = Interceptor { it.proceed(it.request()) }
        val parent = CronetClient.Builder(engine)
            .setReadTimeoutMillis(10).setWriteTimeoutMillis(20).setCallTimeoutMillis(30)
            .setFollowRedirect(false).setCookieJar(CookieJar.NO_COOKIES)
            .setRequestFinishedInfoListener(listener).bindToNetwork(42)
            .addInterceptor(first).addInterceptor(second).addRequestAnnotation("parent")
            .build()
        val builder = parent.newBuilder()
        val copy = builder.build()
        assertSame(engine, copy.cronetEngine)
        assertEquals(10L, copy.readTimeoutMillis)
        assertEquals(20L, copy.writeTimeoutMillis)
        assertEquals(30L, copy.callTimeoutMillis)
        assertFalse(copy.isFollowRedirect)
        assertSame(CookieJar.NO_COOKIES, copy.cookieJar)
        assertSame(listener, copy.requestFinishedInfoListener)
        assertEquals(42L, copy.networkHandle)
        assertSame(parent.dispatcher, copy.dispatcher)

        builder.interceptors().reverse()
        val child = builder.addRequestAnnotation("child").build()
        builder.interceptors().removeAt(0)
        builder.interceptors()[0] = second
        val cleared = builder.clearRequestAnnotations().setCookieJar(null)
            .setRequestFinishedInfoListener(null).bindToNetwork(CronetEngine.UNBIND_NETWORK_HANDLE).build()
        assertEquals(listOf(second), cleared.interceptors)
        assertNull(cleared.annotationList)
        assertNull(cleared.cookieJar)
        assertNull(cleared.requestFinishedInfoListener)
        assertEquals(CronetEngine.UNBIND_NETWORK_HANDLE, cleared.networkHandle)
        assertEquals(listOf(second, first), child.interceptors)
        assertEquals(listOf("parent", "child"), child.annotationList)
        for (client in listOf(parent, copy)) {
            assertEquals(listOf(first, second), client.interceptors)
            assertEquals(listOf("parent"), client.annotationList)
        }
    }

    @Test
    fun derivedExecutorOverridesInheritanceAndExplicitDispatcherWinsInEitherOrder() {
        val parent = CronetClient.Builder(engine).build()
        val child = parent.newBuilder().build()
        assertNull(child.cookieJar)
        assertNull(child.annotationList)
        assertNull(child.requestFinishedInfoListener)
        assertNull(child.networkHandle)
        val request = Request.Builder().url("https://example.com").build()
        val call = child.newCall(request)
        call.execute().use {
            parent.cancelAll()
            assertTrue(call.isCanceled)
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val independent = parent.newBuilder().setCallbackExecutorService(executor).build()
            assertNotSame(parent.dispatcher, independent.dispatcher)
            assertSame(executor, independent.responseCallbackExecutor)
            val explicit = Dispatcher()
            assertSame(explicit, parent.newBuilder().setDispatcher(explicit)
                .setCallbackExecutorService(executor).build().dispatcher)
            assertSame(explicit, parent.newBuilder().setCallbackExecutorService(executor)
                .setDispatcher(explicit).build().dispatcher)
        } finally {
            executor.shutdownNow()
        }
    }
}
