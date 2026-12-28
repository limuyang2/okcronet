package okcronet

class Dispatcher {
    private val calls = mutableSetOf<RealCall>()
    // A delivered response no longer occupies an execution slot but is still cancelable.
    private val downloads = mutableMapOf<SourceCallback, Call>()

    @Synchronized
    internal fun add(call: RealCall) {
        calls.add(call)
    }

    @Synchronized
    internal fun finished(call: RealCall) {
        calls.remove(call)
    }

    @Synchronized
    internal fun track(callback: SourceCallback, call: Call) {
        downloads[callback] = call
    }

    @Synchronized
    internal fun released(callback: SourceCallback) {
        downloads.remove(callback)
    }

    fun cancelAll() {
        val snapshot = synchronized(this) { calls + downloads.values }
        snapshot.forEach { it.cancel() }
    }
}
