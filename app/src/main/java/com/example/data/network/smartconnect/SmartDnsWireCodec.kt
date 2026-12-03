package com.example.data.network.smartconnect

import java.io.ByteArrayOutputStream
import java.net.IDN
import java.net.InetAddress
import java.security.SecureRandom

/**
 * Pure RFC 1035 / RFC 8484 / RFC 7858 DNS wire encoder & validator.
 *
 * Security invariants:
 * - Uses cryptographically random 16-bit Transaction IDs for UDP/TCP/DoT queries.
 * - Verifies QR=1 (response), Transaction ID match, and Question QNAME/QTYPE match.
 * - Detects TC=1 (truncation) so UDP callers cleanly switch to TCP/53 fallback.
 * - Separates RCODE=0+answers, NODATA (RCODE=0 with 0 matching A/AAAA), NXDOMAIN (RCODE=3),
 *   and SERVFAIL/REFUSED/FORMERR.
 * - Preserves queried hostname on returned [InetAddress] instances so TLS SNI & X.509 remain intact.
 */
object SmartDnsWireCodec {

    const val TYPE_A = 1
    const val TYPE_CNAME = 5
    const val TYPE_AAAA = 28
    const val CLASS_IN = 1

    const val RCODE_NOERROR = 0
    const val RCODE_FORMERR = 1
    const val RCODE_SERVFAIL = 2
    const val RCODE_NXDOMAIN = 3
    const val RCODE_NOTIMP = 4
    const val RCODE_REFUSED = 5

    const val MAX_TTL_SECONDS = 1_800L

    private val secureRandom = SecureRandom()

    data class EncodedDnsQuery(
        val transactionId: Int,
        val normalizedHost: String,
        val qtype: Int,
        val packet: ByteArray
    )

    data class ParsedDnsResponse(
        val transactionId: Int,
        val rcode: Int,
        val isTruncated: Boolean,
        val addresses: List<InetAddress>,
        val minTtlSeconds: Long,
        val isSecuritySinkhole: Boolean = false
    )

    fun normalizeHost(hostname: String): String {
        val cleaned = hostname.trim().trimEnd('.')
        require(cleaned.isNotEmpty()) { "Empty DNS hostname" }
        return runCatching { IDN.toASCII(cleaned) }.getOrDefault(cleaned).lowercase()
    }

    fun buildQuery(
        hostname: String,
        qtype: Int,
        transactionId: Int = nextTransactionId(forDoH = false)
    ): EncodedDnsQuery {
        val asciiHost = normalizeHost(hostname)
        val txId = transactionId and 0xFFFF
        val out = ByteArrayOutputStream(64)

        // Header: ID, Flags (RD=1 -> 0x0100), QDCOUNT=1, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)

        val labels = asciiHost.split('.')
        for (label in labels) {
            val labelBytes = label.toByteArray(Charsets.US_ASCII)
            require(labelBytes.size in 1..63) { "Invalid DNS label length for $asciiHost" }
            out.write(labelBytes.size)
            out.write(labelBytes)
        }
        out.write(0x00)

        out.write((qtype ushr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write(0x00)
        out.write(CLASS_IN)

        return EncodedDnsQuery(
            transactionId = txId,
            normalizedHost = asciiHost,
            qtype = qtype,
            packet = out.toByteArray()
        )
    }

    /**
     * Parses and strictly validates a DNS wire response against [expectedQuery].
     * Returns `null` if the packet is malformed, not a response, has a mismatched Transaction ID,
     * or has a mismatched Question QNAME/QTYPE/QCLASS.
     */
    fun parseAndValidateResponse(
        originalHostname: String,
        expectedQuery: EncodedDnsQuery,
        data: ByteArray,
        validateTransactionId: Boolean = true
    ): ParsedDnsResponse? {
        if (data.size < 12) return null

        val respTxId = readU16(data, 0)
        if (validateTransactionId && respTxId != expectedQuery.transactionId) {
            return null
        }

        val flags = readU16(data, 2)
        val isResponse = (flags and 0x8000) != 0
        if (!isResponse) return null

        val isTruncated = (flags and 0x0200) != 0
        val rcode = flags and 0x000F
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)

        if (qdCount < 1) return null

        var offset = 12
        var matchedQuestion = false
        for (i in 0 until qdCount) {
            val nameResult = readDnsName(data, offset) ?: return null
            offset = nameResult.nextOffset
            if (offset + 4 > data.size) return null
            val qtype = readU16(data, offset)
            val qclass = readU16(data, offset + 2)
            offset += 4
            if (i == 0 &&
                nameResult.name.equals(expectedQuery.normalizedHost, ignoreCase = true) &&
                qtype == expectedQuery.qtype &&
                qclass == CLASS_IN
            ) {
                matchedQuestion = true
            }
        }
        if (!matchedQuestion) return null

        if (isTruncated) {
            return ParsedDnsResponse(
                transactionId = respTxId,
                rcode = rcode,
                isTruncated = true,
                addresses = emptyList(),
                minTtlSeconds = 0L
            )
        }

        data class RawAnswerRr(
            val ownerLower: String,
            val type: Int,
            val ttl: Long,
            val cnameTargetLower: String? = null,
            val address: InetAddress? = null
        )

        val parsedRrs = ArrayList<RawAnswerRr>(anCount.coerceAtMost(64))

        for (i in 0 until anCount) {
            val rrName = readDnsName(data, offset) ?: break
            offset = rrName.nextOffset
            if (offset + 10 > data.size) break

            val type = readU16(data, offset)
            val rrClass = readU16(data, offset + 2)
            val ttl = readU32(data, offset + 4)
            val rdLength = readU16(data, offset + 8)
            offset += 10
            if (offset + rdLength > data.size) break

            if (rrClass == CLASS_IN) {
                val ownerLower = rrName.name.trimEnd('.').lowercase()
                when {
                    type == TYPE_CNAME -> {
                        val target = readDnsName(data, offset)?.name?.trimEnd('.')?.lowercase()
                        if (!target.isNullOrEmpty()) {
                            parsedRrs.add(
                                RawAnswerRr(
                                    ownerLower = ownerLower,
                                    type = TYPE_CNAME,
                                    ttl = ttl,
                                    cnameTargetLower = target
                                )
                            )
                        }
                    }
                    (expectedQuery.qtype == TYPE_A && type == TYPE_A && rdLength == 4) ||
                        (expectedQuery.qtype == TYPE_AAAA && type == TYPE_AAAA && rdLength == 16) -> {
                        val addrBytes = data.copyOfRange(offset, offset + rdLength)
                        runCatching {
                            InetAddress.getByAddress(originalHostname, addrBytes)
                        }.getOrNull()?.let { inet ->
                            parsedRrs.add(
                                RawAnswerRr(
                                    ownerLower = ownerLower,
                                    type = type,
                                    ttl = ttl,
                                    address = inet
                                )
                            )
                        }
                    }
                }
            }
            offset += rdLength
        }

        // Follow the CNAME chain starting from QNAME so we compute the true minimum TTL
        // across all relevant CNAME hops and terminal A/AAAA records (including TTL = 0).
        val chainOwners = LinkedHashSet<String>()
        val chainCnames = mutableListOf<RawAnswerRr>()
        var currentOwner = expectedQuery.normalizedHost.trimEnd('.').lowercase()
        chainOwners.add(currentOwner)
        var cnameHops = 0
        while (cnameHops < 16) {
            val cnameRr = parsedRrs.firstOrNull {
                it.type == TYPE_CNAME && it.ownerLower == currentOwner && it.cnameTargetLower != null
            } ?: break
            chainCnames.add(cnameRr)
            val nextOwner = cnameRr.cnameTargetLower!!
            if (!chainOwners.add(nextOwner)) break // loop guard
            currentOwner = nextOwner
            cnameHops++
        }

        val matchingAddressRrs = parsedRrs.filter {
            it.address != null && it.ownerLower in chainOwners
        }

        var minTtl = Long.MAX_VALUE
        for (cnameRr in chainCnames) {
            if (cnameRr.ttl < minTtl) minTtl = cnameRr.ttl
        }

        val addresses = mutableListOf<InetAddress>()
        var sawSinkhole = false
        for (rr in matchingAddressRrs) {
            val addr = rr.address ?: continue
            if (rr.ttl < minTtl) minTtl = rr.ttl
            if (addr.isAnyLocalAddress) {
                sawSinkhole = true
            } else {
                addresses.add(addr)
            }
        }

        // Never extend a server's real TTL: preserve TTL=0 (do not cache) and short TTLs (<15s).
        // Only apply an upper safety cap (MAX_TTL_SECONDS).
        val effectiveTtl = when {
            minTtl == Long.MAX_VALUE -> 0L
            minTtl <= 0L -> 0L
            else -> minTtl.coerceAtMost(MAX_TTL_SECONDS)
        }

        return ParsedDnsResponse(
            transactionId = respTxId,
            rcode = rcode,
            isTruncated = false,
            addresses = addresses,
            minTtlSeconds = effectiveTtl,
            isSecuritySinkhole = sawSinkhole && addresses.isEmpty()
        )
    }

    fun nextTransactionId(forDoH: Boolean): Int {
        // RFC 8484 Section 4.1 recommends ID=0 for DoH caching friendliness
        if (forDoH) return 0
        return secureRandom.nextInt(0xFFFF) + 1
    }

    private data class NameReadResult(val name: String, val nextOffset: Int)

    private fun readDnsName(data: ByteArray, startOffset: Int): NameReadResult? {
        val labels = mutableListOf<String>()
        var offset = startOffset
        var jumped = false
        var returnOffset = startOffset
        var hops = 0
        val visitedOffsets = HashSet<Int>()

        while (offset < data.size && hops < 128) {
            if (!visitedOffsets.add(offset)) return null // Pointer loop protection
            val len = data[offset].toInt() and 0xFF
            when {
                len == 0 -> {
                    if (!jumped) returnOffset = offset + 1
                    return NameReadResult(labels.joinToString("."), returnOffset)
                }
                (len and 0xC0) == 0xC0 -> {
                    if (offset + 2 > data.size) return null
                    val pointer = ((len and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                    if (pointer >= data.size) return null
                    if (!jumped) {
                        returnOffset = offset + 2
                        jumped = true
                    }
                    offset = pointer
                    hops++
                }
                (len and 0xC0) != 0 -> return null
                else -> {
                    offset += 1
                    if (offset + len > data.size) return null
                    labels.add(String(data, offset, len, Charsets.US_ASCII))
                    offset += len
                    hops++
                }
            }
        }
        return null
    }

    private fun readU16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun readU32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }
}
