package com.kid.core

import java.net.URI
import java.time.Instant

/** What a grownup who is with the player needs to open the challenge on their own phone. */
public data class ParentCode(
    /** The code the grownup types at [website]. */
    val code: String,
    /** The link to show as a QR code, exactly as received. */
    val url: String,
    /** The host of [url], where the grownup types the code. */
    val website: String,
    /** When the code stops working; call `refreshParentCode()` once it has passed. */
    val expiresAt: Instant?,
) {
    public companion object {
        /** The challenge's parent code, or null unless it carries both the code and the link. */
        @KIDInternalApi
        public fun of(challenge: Challenge): ParentCode? {
            val code = challenge.oneTimePassword?.takeIf { it.isNotEmpty() } ?: return null
            val url = challenge.url ?: return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
            val website = if (uri.port == -1) host else "$host:${uri.port}"
            val expiresAt = challenge.otpExpiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            return ParentCode(code, url, website, expiresAt)
        }
    }
}
