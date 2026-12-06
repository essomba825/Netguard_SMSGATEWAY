package org.fossify.messages.helpers

import java.net.URL

object GatewayApiUrl {
    fun build(serverUrl: String, endpoint: String): URL {
        val base = serverUrl.trim().trimEnd('/')
        val path = endpoint.trimStart('/')
        val normalizedPath = if (base.endsWith("/api", ignoreCase = true) && path.startsWith("api/", ignoreCase = true)) {
            path.substring(4)
        } else {
            path
        }
        return URL("$base/$normalizedPath")
    }
}
