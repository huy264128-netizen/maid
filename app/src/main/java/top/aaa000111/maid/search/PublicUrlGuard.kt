package top.aaa000111.maid.search

import java.net.InetAddress
import java.net.URI

/**
 * 统一的外部网页/资源下载公网目标安全守卫（防 SSRF / DNS Rebinding）：
 * 统一拦截环回、未指定地址、链路本地、私网（RFC1918）、运营商级 NAT（`100.64.0.0/10`）、
 * 多播/保留段、IPv6 ULA（`fc00::/7`）及 IPv4-mapped IPv6 等非公网单播地址。
 */
internal object PublicUrlGuard {

    private val IPV4_DOTTED_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val NUMERIC_OR_ALT_IPV4_REGEX = Regex(
        "^(0x[0-9a-f]+|\\d+)(\\.(0x[0-9a-f]+|\\d+)){0,3}$",
        RegexOption.IGNORE_CASE,
    )

    fun isDisallowedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address ?: return true
        return when (bytes.size) {
            4 -> isDisallowedIpv4Bytes(bytes)
            16 -> isDisallowedIpv6Bytes(bytes)
            else -> true
        }
    }

    private fun isDisallowedIpv4Bytes(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        return b0 == 0 || // 0.0.0.0/8
            b0 == 10 || // 10.0.0.0/8
            b0 == 127 || // 127.0.0.0/8
            (b0 == 100 && b1 in 64..127) || // 100.64.0.0/10 (CGNAT)
            (b0 == 169 && b1 == 254) || // 169.254.0.0/16
            (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12
            (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) || // 192.0.0.0/24, 192.0.2.0/24
            (b0 == 192 && b1 == 168) || // 192.168.0.0/16
            (b0 == 198 && (b1 in 18..19 || (b1 == 51 && b2 == 100))) || // 198.18.0.0/15, 198.51.100.0/24
            (b0 == 203 && b1 == 0 && b2 == 113) || // 203.0.113.0/24
            b0 >= 224 // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved
    }

    private fun isDisallowedIpv6Bytes(bytes: ByteArray): Boolean {
        // IPv4-mapped (::ffff:x.x.x.x) or IPv4-compatible (::x.x.x.x)
        val prefixZeros = (0 until 10).all { bytes[it].toInt() == 0 }
        if (prefixZeros) {
            val b10 = bytes[10].toInt() and 0xFF
            val b11 = bytes[11].toInt() and 0xFF
            if ((b10 == 0 && b11 == 0) || (b10 == 0xFF && b11 == 0xFF)) {
                return isDisallowedIpv4Bytes(bytes.copyOfRange(12, 16))
            }
        }
        // 仅允许全球单播地址 2000::/3（排除 ::1, fc00::/7, fe80::/10, ff00::/8, 64:ff9b::/96 等；同时排除 2002::/16 6to4 与 2001:db8::/32 文档段）
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 and 0xE0) != 0x20) {
            return true
        }
        // 2001:0db8::/32 documentation
        if (b0 == 0x20 && b1 == 0x01 &&
            (bytes[2].toInt() and 0xFF) == 0x0D &&
            (bytes[3].toInt() and 0xFF) == 0xB8
        ) {
            return true
        }
        // 2002::/16 6to4 embeds IPv4 in bytes[2..5]
        if (b0 == 0x20 && b1 == 0x02) {
            return isDisallowedIpv4Bytes(bytes.copyOfRange(2, 6))
        }
        return false
    }

    /**
     * 静态主机名与字面量 IP 校验（不触发网络 DNS 解析）。
     */
    fun isDisallowedHostSyntax(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return true
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme != "http" && scheme != "https") return true
        if (uri.rawUserInfo != null) return true

        val rawHost = uri.host?.trim()?.lowercase()?.trimEnd('.')
            ?.removePrefix("[")?.removeSuffix("]")
            .orEmpty()
        if (rawHost.isEmpty()) return true

        if (rawHost == "localhost" ||
            rawHost.endsWith(".localhost") ||
            rawHost.endsWith(".local") ||
            rawHost.endsWith(".internal") ||
            rawHost.endsWith(".home.arpa")
        ) {
            return true
        }

        // 非标准十进制/十六进制/八进制简写 IPv4（例如 2130706433、0177.0.0.1、0x7f000001）一律拦截
        if (!IPV4_DOTTED_REGEX.matches(rawHost) && NUMERIC_OR_ALT_IPV4_REGEX.matches(rawHost)) {
            return true
        }

        // 标准 IPv4 点分十进制（同时拦截前导零八进制歧义如 010.0.0.1）或 IPv6 字面量
        if (IPV4_DOTTED_REGEX.matches(rawHost)) {
            val octets = rawHost.split('.')
            if (octets.any { (it.length > 1 && it.startsWith('0')) || (it.toIntOrNull() ?: 999) > 255 }) {
                return true
            }
            val parsed = runCatching {
                InetAddress.getByAddress(ByteArray(4) { i -> octets[i].toInt().toByte() })
            }.getOrNull() ?: return true
            return isDisallowedAddress(parsed)
        }

        if (rawHost.contains(':')) {
            if (rawHost.contains('%')) return true // zone index
            val parsed = runCatching { InetAddress.getByName("[$rawHost]") }.getOrNull() ?: return true
            return isDisallowedAddress(parsed)
        }

        return false
    }

    /**
     * 结合主机名语法与 DNS 解析校验目标是否全部解析为合法的公网单播地址。
     */
    fun isPublicResolvedUrl(
        url: String,
        dnsResolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    ): Boolean {
        if (isDisallowedHostSyntax(url)) return false
        val host = runCatching { URI(url.trim()).host?.trim()?.trimEnd('.') }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        val addresses = runCatching { dnsResolver(host) }.getOrNull() ?: return false
        return addresses.isNotEmpty() && addresses.none(::isDisallowedAddress)
    }
}
