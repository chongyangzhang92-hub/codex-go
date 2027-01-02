/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.core.net

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * An internal route understood by the existing Chat adapters. The app intercepts it
 * before connection selection. No HTTP server or API key is created on the phone.
 */
object OnDeviceRoute : Interceptor {
    private const val NAME = "127.0.0.1"
    private const val PATH = "/_codex_go/device/"
    private const val PORT = 1

    fun baseUrl(model: String): String {
        require(model.matches(Regex("[a-z0-9-]+")))
        return "http://" + NAME + ":" + PORT + PATH + model + "/v1"
    }

    fun matches(url: HttpUrl) = url.host == NAME && url.port == PORT && url.encodedPath.startsWith(PATH)

    @Volatile private var local: ((Interceptor.Chain) -> Response)? = null

    fun register(handler: (Interceptor.Chain) -> Response) { local = handler }

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!matches(chain.request().url)) return chain.proceed(chain.request())
        return local?.invoke(chain) ?: throw IOException("On-device inference has not started")
    }
}
