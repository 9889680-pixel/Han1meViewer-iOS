package com.yenaly.han1meviewer.shared.network

import io.ktor.client.HttpClient

/**
 * HTTP client that bypasses the system proxy settings.
 *
 * Used only for the splash token lines (bare-IP http on a
 * nonstandard port): URLSession otherwise hands those requests to
 * the system proxy, whose node rejects the nonstandard port, so
 * the token never lands on device even though the same lines
 * answer fine direct. Everything else keeps the regular client
 * and its proxy routing.
 */
internal expect fun createDirectHttpClient(): HttpClient
