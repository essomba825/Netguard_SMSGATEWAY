package org.fossify.messages.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class GatewayApiUrlTest {
    @Test
    fun `root server address includes api version path`() {
        assertEquals(
            "https://pelou.isroot.in/api/v1/auth/login/",
            GatewayApiUrl.build("https://pelou.isroot.in/", "api/v1/auth/login/").toString(),
        )
    }

    @Test
    fun `api base address does not duplicate api prefix`() {
        assertEquals(
            "https://pelou.isroot.in/api/v1/auth/login/",
            GatewayApiUrl.build("https://pelou.isroot.in/api/", "api/v1/auth/login/").toString(),
        )
    }
}
