package app.hermes.companion.data.remote

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

internal class MemoryCookieJar(private val permits: (HttpUrl) -> Boolean = { true }) : CookieJar {
    private val lock = Any()
    private val stored = mutableListOf<Cookie>()
    private var generation = 0L
    private val requestGeneration = ThreadLocal<Long>()

    /** OkHttp executes its cookie callbacks synchronously inside this interceptor scope. */
    fun <T> withinSession(request: () -> T): T {
        val previous = requestGeneration.get()
        requestGeneration.set(synchronized(lock) { generation })
        return try { request() } finally {
            if (previous == null) requestGeneration.remove() else requestGeneration.set(previous)
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (!permits(url)) return
        synchronized(lock) {
            if (requestGeneration.get()?.let { it != generation } == true) return
            cookies.forEach { incoming ->
                stored.removeAll { it.name == incoming.name && it.matches(url) }
                stored.add(incoming)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        synchronized(lock) {
            stored.removeAll { it.expiresAt <= System.currentTimeMillis() }
            if (permits(url) && requestGeneration.get()?.let { it != generation } != true)
                stored.filter { it.matches(url) } else emptyList()
        }

    fun clear() {
        synchronized(lock) { generation++; stored.clear() }
    }
}
