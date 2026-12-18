package com.yenaly.han1meviewer.shared.network

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Han1meHttpClientTest {
    @Test
    fun cloudflareFooterTextIsNotAChallenge() {
        val body = "<html><footer>Protected by Cloudflare</footer></html>"

        assertFalse(body.hasCloudflareChallengeBody())
    }

    @Test
    fun cloudflareChallengeMarkersAreDetected() {
        val body = "<script>window._cf_chl_opt = {}</script>"

        assertTrue(body.hasCloudflareChallengeBody())
    }

    @Test
    fun cloudflareJsdScriptOnRealPageIsNotAChallenge() {
        // 91Porn's real 200 pages embed the JSD script; treating it as
        // a challenge looped the verification sheet forever.
        val body = """<html><article class="vitem"></article><script>
            var u='/cdn-cgi/challenge-platform/scripts/jsd/main.js?ray=abc';
            </script></html>"""

        assertFalse(body.hasCloudflareChallengeBody())
        assertTrue(
            "<script src=\"/cdn-cgi/challenge-platform/h/g/orchestrate/chl_page/v1\"></script>"
                .hasCloudflareChallengeBody()
        )
    }

    @Test
    fun cloudflareIpBlockPageIsDetected() {
        val body = """<title>Attention Required! | Cloudflare</title>
            <h1 data-translate="block_headline">Sorry, you have been blocked</h1>
            <span>Cloudflare Ray ID: abc123</span>"""

        assertTrue(body.hasCloudflareIpBlockBody())
        assertFalse("<footer>Protected by Cloudflare</footer>".hasCloudflareIpBlockBody())
    }
}
