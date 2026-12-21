package com.github.kr328.clash.service

/** Confined to service main callbacks, including completion after withContext. */
internal class ProfileWorkQueue {
    private var latest = 0
    private val active = mutableSetOf<String>()

    fun start(id: Int, key: String): Boolean {
        latest = id
        return active.add(key)
    }

    fun finish(key: String): Int? {
        check(active.remove(key))
        return latest.takeIf { active.isEmpty() }
    }
}

internal fun subscriptionStatus(error: Throwable): String? =
    Regex("""subscription HTTP ([1-5][0-9]{2})""")
        .find(error.message.orEmpty())?.groupValues?.get(1)?.let { "HTTP $it" }
