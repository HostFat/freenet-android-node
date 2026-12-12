package org.freenet.androidnode

import android.content.Intent
import android.net.Uri

/**
 * Resolves shareable Freenet links (`https://freenet.org/open#<contract-id>/...`
 * and `freenet:<contract-id>/...`) to local node URLs
 * (`http://127.0.0.1:7509/v1/contract/web/<contract-id>/...`) so the app opens
 * them directly on the local node without routing through `freenet.org/open`.
 *
 * Validation matches the canonical 32-byte Base58 contract ID and path-safety
 * checks enforced by `https://freenet.org/open`.
 */
internal object FreenetOpenLink {
    private const val LOCAL_WEB_PREFIX = "http://127.0.0.1:7509/v1/contract/web/"
    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val CONTRACT_ID_BYTES = 32
    private const val MAX_ID_LENGTH = 64
    private const val MAX_REST_LENGTH = 2000

    private val BASE58_VALUES: IntArray = IntArray(128) { -1 }.apply {
        for (i in BASE58_ALPHABET.indices) {
            this[BASE58_ALPHABET[i].code] = i
        }
    }

    private val OPEN_LINK_PATTERN = Regex(
        """^(https?)://(?:www\.)?freenet\.org(?::(\d+))?/open/?(?:\?[^#]*)?#(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SCHEME_LINK_PATTERN = Regex(
        """^freenet:(?://)?(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val LOCAL_CONTRACT_PATTERN = Regex(
        """^http://127\.0\.0\.1:7509/v1/contract/web/(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val CONTRACT_ROOT_PATTERN = Regex(
        """^(http://127\.0\.0\.1:7509/v1/contract/web/[^/?#]+)(?:/|$|[?#])""",
    )
    private val CONTRACT_NO_SLASH_ROOT_PATTERN = Regex(
        """^(http://127\.0\.0\.1:7509/v1/contract/web/[^/?#]+)([?#].*)?$""",
    )
    private val ALLOWED_REST_PATTERN = Regex(
        """^[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%{}|^]*$""",
    )

    fun toLocalUrl(uri: Uri?): String? = uri?.toString()?.let(::toLocalUrl)

    fun contractRoot(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val prefix = CONTRACT_ROOT_PATTERN.find(url)?.groupValues?.getOrNull(1) ?: return null
        return "$prefix/"
    }

    fun normalizeContractUrl(url: String): String {
        val match = CONTRACT_NO_SLASH_ROOT_PATTERN.matchEntire(url) ?: return url
        return "${match.groupValues[1]}/${match.groupValues[2]}"
    }

    fun toLocalUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val payload = extractPayload(trimmed) ?: return null
        val (id, rest) = splitPayload(payload)
        if (!isValidContractId(id) || !isValidRest(rest)) return null
        val normalizedRest = if (rest.startsWith("/")) rest else "/$rest"
        return LOCAL_WEB_PREFIX + id + normalizedRest
    }

    /**
     * Extracts the first valid Freenet link (`freenet:...`, `freenet.org/open#...`,
     * or `http://127.0.0.1:7509/v1/contract/web/...`) from a raw link or shared
     * plain-text message.
     */
    fun extractFromText(raw: String?): String? {
        val text = raw?.trim() ?: return null
        if (text.isEmpty()) return null
        resolveSingleCandidate(text)?.let { return it }
        for (token in text.split(Regex("""\s+"""))) {
            val cleaned = token.trimStart('<', '(', '[', '"', '\'')
                .trimEnd('>', ')', ']', '"', '\'', '.', ',', ';', '!', '?')
            resolveSingleCandidate(cleaned)?.let { return it }
        }
        return null
    }

    fun extractFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> extractFromText(intent.dataString)
            Intent.ACTION_SEND -> {
                val extra = intent.getStringExtra(Intent.EXTRA_TEXT)
                extractFromText(extra) ?: extractFromText(intent.getStringExtra(Intent.EXTRA_SUBJECT))
            }
            else -> null
        }
    }

    private fun resolveSingleCandidate(candidate: String): String? {
        if (candidate.isEmpty()) return null
        toLocalUrl(candidate)?.let { return it }
        LOCAL_CONTRACT_PATTERN.matchEntire(candidate)?.let { match ->
            val (id, rest) = splitPayload(match.groupValues[1])
            if (isValidContractId(id) && isValidRest(rest)) {
                val normalizedRest = if (rest.startsWith("/")) rest else "/$rest"
                return LOCAL_WEB_PREFIX + id + normalizedRest
            }
        }
        return null
    }

    private fun extractPayload(url: String): String? {
        OPEN_LINK_PATTERN.matchEntire(url)?.let { match ->
            val scheme = match.groupValues[1].lowercase()
            val port = match.groupValues[2]
            val portOk = port.isEmpty() ||
                (scheme == "https" && port == "443") ||
                (scheme == "http" && port == "80")
            return if (portOk) match.groupValues[3] else null
        }
        SCHEME_LINK_PATTERN.matchEntire(url)?.let { match ->
            return match.groupValues[1]
        }
        return null
    }

    private fun splitPayload(payload: String): Pair<String, String> {
        var idx = 0
        while (idx < payload.length) {
            val ch = payload[idx]
            if (ch == '/' || ch == '?' || ch == '#') break
            idx++
        }
        return payload.substring(0, idx) to payload.substring(idx)
    }

    internal fun isValidContractId(id: String): Boolean {
        if (id.isEmpty() || id.length > MAX_ID_LENGTH) return false
        val decoded = decodeBase58(id) ?: return false
        if (decoded.size != CONTRACT_ID_BYTES) return false
        return encodeBase58(decoded) == id
    }

    private fun decodeBase58(input: String): ByteArray? {
        val digits = ArrayList<Int>(48)
        var leadingZeros = 0
        var countingLeading = true
        for (i in input.indices) {
            val ch = input[i]
            val code = ch.code
            if (code >= BASE58_VALUES.size) return null
            val value = BASE58_VALUES[code]
            if (value < 0) return null
            if (countingLeading && ch == '1') {
                leadingZeros++
                continue
            }
            countingLeading = false
            var carry = value
            for (j in digits.indices) {
                carry += digits[j] * 58
                digits[j] = carry and 0xFF
                carry = carry ushr 8
            }
            while (carry > 0) {
                digits.add(carry and 0xFF)
                carry = carry ushr 8
            }
        }
        val out = ByteArray(leadingZeros + digits.size)
        for (i in digits.indices) {
            out[leadingZeros + digits.size - 1 - i] = digits[i].toByte()
        }
        return out
    }

    private fun encodeBase58(input: ByteArray): String {
        var leadingZeros = 0
        while (leadingZeros < input.size && input[leadingZeros].toInt() == 0) {
            leadingZeros++
        }
        val digits = ArrayList<Int>(48)
        for (i in leadingZeros until input.size) {
            var carry = input[i].toInt() and 0xFF
            for (j in digits.indices) {
                carry += digits[j] shl 8
                digits[j] = carry % 58
                carry /= 58
            }
            while (carry > 0) {
                digits.add(carry % 58)
                carry /= 58
            }
        }
        val sb = StringBuilder(leadingZeros + digits.size)
        repeat(leadingZeros) { sb.append('1') }
        for (i in digits.size - 1 downTo 0) {
            sb.append(BASE58_ALPHABET[digits[i]])
        }
        return sb.toString()
    }

    private fun isValidRest(rest: String): Boolean {
        if (rest.length > MAX_REST_LENGTH) return false
        if (!ALLOWED_REST_PATTERN.matches(rest)) return false
        if (rest.startsWith("//")) return false
        var i = 0
        while (i < rest.length) {
            if (rest[i] == '%') {
                if (i + 2 >= rest.length) return false
                val hi = hexDigit(rest[i + 1])
                val lo = hexDigit(rest[i + 2])
                if (hi < 0 || lo < 0) return false
                val byteVal = (hi shl 4) or lo
                if (byteVal <= 31 || byteVal == 127) return false
                i += 3
                continue
            }
            i++
        }
        val pathEnd = rest.indexOfFirst { it == '?' || it == '#' }.let {
            if (it < 0) rest.length else it
        }
        val path = rest.substring(0, pathEnd)
        for (segment in path.split('/')) {
            val lower = segment.lowercase()
            if (lower == "." || lower == "%2e" ||
                lower == ".." || lower == ".%2e" || lower == "%2e." || lower == "%2e%2e"
            ) {
                return false
            }
        }
        return true
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }
}
