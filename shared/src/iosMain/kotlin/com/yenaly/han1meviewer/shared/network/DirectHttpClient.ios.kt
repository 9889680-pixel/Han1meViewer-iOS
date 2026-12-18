package com.yenaly.han1meviewer.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout

internal actual fun createDirectHttpClient(): HttpClient = HttpClient(Darwin) {
    engine {
        configureSession {
            // Explicitly disable every proxy kind for this session.
            // An empty dictionary is ambiguous: Apple's docs only
            // promise that nil means "system settings", and the
            // empty-dictionary round still failed on device, so
            // name each CFNetwork enable key with 0 and leave
            // nothing to inherit. This bypasses the system HTTP
            // proxy only; a packet-tunnel VPN still routes by its
            // own rules, which no session setting can override.
            setConnectionProxyDictionary(
                mapOf<Any?, Any?>(
                    "HTTPEnable" to 0,
                    "HTTPSEnable" to 0,
                    "SOCKSEnable" to 0,
                    "ProxyAutoConfigEnable" to 0,
                    "ProxyAutoDiscoveryEnable" to 0,
                ),
            )
        }
    }
    install(HttpTimeout) {
        requestTimeoutMillis = 15_000
        connectTimeoutMillis = 8_000
        socketTimeoutMillis = 15_000
    }
}
