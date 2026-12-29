package org.aralozkaya.weardo.shared.model

import java.io.ByteArrayOutputStream
import java.net.IDN
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin helpers for CalDAV origin comparison and cross-platform (Kotlin/SQLite UTF-8)
 * directory ordering.
 */
object CalDavUrlUtils {
    private data class ParsedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOrigin(rawUrl: String): ParsedOrigin? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = trimmed.substring(0, schemeEnd).lowercase(Locale.ROOT)
        val defaultPort = when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
        val authorityStart = schemeEnd + 3
        var authorityEnd = authorityStart
        while (authorityEnd < trimmed.length) {
            when (trimmed[authorityEnd]) {
                '/', '?', '#', '\\' -> break
                else -> authorityEnd++
            }
        }
        val authority = trimmed.substring(authorityStart, authorityEnd)
        if (authority.isEmpty()) return null
        val atIndex = authority.lastIndexOf('@')
        val hostPort = if (atIndex != -1) authority.substring(atIndex + 1) else authority
        if (hostPort.isEmpty()) return null

        val (canonicalHost, effectivePort) = if (hostPort.startsWith("[")) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) return null
            val ipv6Literal = hostPort.substring(1, closeBracket)
            val remainder = hostPort.substring(closeBracket + 1)
            val port = parsePortSuffix(remainder, defaultPort) ?: return null
            val bytes = decodeIpv6(ipv6Literal) ?: return null
            canonicalizeIpv6Bytes(bytes) to port
        } else {
            val colonIndex = hostPort.indexOf(':')
            val rawHost: String
            val port: Int
            if (colonIndex != -1) {
                if (hostPort.indexOf(':', colonIndex + 1) != -1) return null
                rawHost = hostPort.substring(0, colonIndex)
                port = parsePortSuffix(hostPort.substring(colonIndex), defaultPort) ?: return null
            } else {
                rawHost = hostPort
                port = defaultPort
            }
            if (rawHost.isEmpty()) return null
            val decoded = percentDecodeUtf8(rawHost)
            val ascii = try {
                IDN.toASCII(decoded).lowercase(Locale.ROOT)
            } catch (_: Exception) {
                return null
            }
            if (ascii.isEmpty() || containsInvalidHostChar(ascii)) return null
            ascii to port
        }
        return ParsedOrigin(scheme = scheme, host = canonicalHost, port = effectivePort)
    }

    private fun parsePortSuffix(remainder: String, defaultPort: Int): Int? {
        if (remainder.isEmpty()) return defaultPort
        if (!remainder.startsWith(":")) return null
        val portText = remainder.substring(1)
        if (portText.isEmpty()) return defaultPort
        if (!portText.all { it in '0'..'9' }) return null
        val parsed = portText.toIntOrNull() ?: return null
        return parsed.takeIf { it in 1..65535 }
    }

    private fun percentDecodeUtf8(input: String): String {
        if ('%' !in input) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val d1 = hexDigit(input[i + 1])
                val d2 = hexDigit(input[i + 2])
                if (d1 != -1 && d2 != -1) {
                    out.write((d1 shl 4) or d2)
                    i += 3
                    continue
                }
            }
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            out.write(input.substring(i, i + charCount).toByteArray(StandardCharsets.UTF_8))
            i += charCount
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun containsInvalidHostChar(asciiHost: String): Boolean {
        for (ch in asciiHost) {
            if (ch <= '\u001f' || ch >= '\u007f') return true
            if (ch in " #%/:?@[\\]") return true
        }
        return false
    }

    private fun canonicalizeIpv6Bytes(bytes: ByteArray): String {
        // Match OkHttp HttpUrl: IPv4-mapped IPv6 addresses canonicalize to dotted-quad IPv4.
        val isIpv4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
            bytes[10] == 0xff.toByte() &&
            bytes[11] == 0xff.toByte()
        if (isIpv4Mapped) {
            return "${bytes[12].toInt() and 0xff}.${bytes[13].toInt() and 0xff}." +
                "${bytes[14].toInt() and 0xff}.${bytes[15].toInt() and 0xff}"
        }
        val hex = "0123456789abcdef"
        val sb = StringBuilder(5 + 32).append("ipv6:")
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(hex[v ushr 4]).append(hex[v and 0x0f])
        }
        return sb.toString()
    }

    private fun decodeIpv6(input: String): ByteArray? {
        if (input.isEmpty() || '%' in input) return null
        val address = ByteArray(16)
        var b = 0
        var compress = -1
        var groupOffset = -1
        var i = 0
        val limit = input.length

        while (i < limit) {
            if (b == address.size) return null

            if (i + 2 <= limit && input.startsWith("::", startIndex = i)) {
                if (compress != -1) return null
                i += 2
                b += 2
                compress = b
                if (i == limit) break
            } else if (b != 0) {
                if (input.startsWith(":", startIndex = i)) {
                    i++
                } else if (input.startsWith(".", startIndex = i)) {
                    if (b < 2 || b + 2 > address.size) return null
                    if (!decodeIpv4Suffix(input, groupOffset, limit, address, b - 2)) return null
                    b += 2
                    break
                } else {
                    return null
                }
            }

            if (b + 2 > address.size) return null

            var value = 0
            groupOffset = i
            while (i < limit) {
                val digit = hexDigit(input[i])
                if (digit == -1) break
                value = (value shl 4) + digit
                i++
            }
            val groupLength = i - groupOffset
            if (groupLength == 0 || groupLength > 4) return null

            address[b++] = ((value ushr 8) and 0xff).toByte()
            address[b++] = (value and 0xff).toByte()
        }

        if (b != address.size) {
            if (compress == -1) return null
            System.arraycopy(address, compress, address, address.size - (b - compress), b - compress)
            java.util.Arrays.fill(address, compress, compress + (address.size - b), 0.toByte())
        }
        return address
    }

    private fun decodeIpv4Suffix(
        input: String,
        pos: Int,
        limit: Int,
        address: ByteArray,
        addressOffset: Int,
    ): Boolean {
        if (pos < 0 || addressOffset < 0 || addressOffset + 4 > address.size) return false
        var b = addressOffset
        var i = pos
        while (i < limit) {
            if (b == addressOffset + 4) return false
            if (b != addressOffset) {
                if (input[i] != '.') return false
                i++
            }
            var value = 0
            val groupOffset = i
            while (i < limit) {
                val c = input[i]
                if (c !in '0'..'9') break
                if (value == 0 && groupOffset != i) return false
                value = (value * 10) + (c - '0')
                if (value > 255) return false
                i++
            }
            if (i - groupOffset == 0) return false
            address[b++] = value.toByte()
        }
        return b == addressOffset + 4
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    /**
     * Returns true iff both [expectedUrl] and [candidateUrl] are valid `http`/`https` URLs
     * sharing the exact same scheme, canonicalized host (Unicode/Punycode and IPv6), and
     * effective port.
     */
    fun isSameOrigin(expectedUrl: String, candidateUrl: String): Boolean {
        val expected = parseOrigin(expectedUrl) ?: return false
        val candidate = parseOrigin(candidateUrl) ?: return false
        return expected == candidate
    }

    /**
     * Compares two strings by Unicode scalar value (code point) order, which matches SQLite's
     * UTF-8 `BINARY` collation even for supplementary characters such as emoji vs fullwidth text.
     */
    fun compareCodePoints(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length
        while (i < lenA && j < lenB) {
            val cpA = a.codePointAt(i)
            val cpB = b.codePointAt(j)
            if (cpA != cpB) return cpA.compareTo(cpB)
            i += Character.charCount(cpA)
            j += Character.charCount(cpB)
        }
        return (lenA - i).compareTo(lenB - j)
    }

    fun <T> compareDirectories(
        nameOf: (T) -> String,
        urlOf: (T) -> String,
    ): Comparator<T> = Comparator { a, b ->
        val nameCmp = compareCodePoints(nameOf(a), nameOf(b))
        if (nameCmp != 0) nameCmp else compareCodePoints(urlOf(a), urlOf(b))
    }

    val DIRECTORY_COMPARATOR: Comparator<CalDavDirectory> =
        compareDirectories(nameOf = { it.displayName }, urlOf = { it.url })
}
