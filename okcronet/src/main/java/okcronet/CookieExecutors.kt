package okcronet

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// A blocked save must not prevent other calls from loading their request cookies.
internal val cookieReads = cookieExecutor("CookieRead")
internal val cookieWrites = cookieExecutor("Cookie")

private fun cookieExecutor(name: String): ThreadPoolExecutor {
    val sequence = AtomicInteger()
    return ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64),
        { task -> Thread(task, "OkCronet $name-${sequence.incrementAndGet()}").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
}
