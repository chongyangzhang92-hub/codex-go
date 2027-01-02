/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.core.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OnDeviceRouteTest {
    @Test fun ordinaryLocalServersAreUnaffected() {
        val base = OnDeviceRoute.baseUrl("gemma-test")
        assertTrue(OnDeviceRoute.matches((base + "/chat/completions").toHttpUrl()))
        for (url in listOf(
            "http://127.0.0.1:1/v1/responses",
            "http://127.0.0.1:3425/v1",
            base.replace(":1/", ":9911/"),
            base.replace("127.0.0.1", "thirdparty.test"),
        )) assertFalse(OnDeviceRoute.matches(url.toHttpUrl()))
        assertThrows(IllegalArgumentException::class.java) { OnDeviceRoute.baseUrl("../escape") }
    }

    @Test fun sharedClientsInterceptBeforeAnyNetworkOperation() {
        val route = OnDeviceRoute.baseUrl("device") + "/models"
        val app = SolSharedHttp.newBuilder().addInterceptor(Interceptor { error("Unexpected network call") }).build()
        OnDeviceRoute.register { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("local".toResponseBody()).build()
        }
        app.newCall(Request.Builder().url(route).build()).execute().use {
            assertEquals("local", it.body!!.string())
        }
    }
}
