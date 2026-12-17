package io.github.panictitan.miracast.miracast

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure-JVM RFC 6762 / RFC 6763 mDNS query parser and response builder for `_display._tcp` ([MS-MICE]).
 *
 * Ensures Windows `dnsapi.dll` (`DnsServiceResolve` / `DnsStartMulticastQuery`) and
 * `dafAspInfraProvider.dll` (`DafDnsSd` -> `DevCreateObjectQueryEx`) receive the queried RR types
 * directly in the Answer (`AN`) section rather than an unrelated `PTR`-only `AN` section.
 */
internal object MiceDnsCodec {
    const val TYPE_A = 1
    const val TYPE_PTR = 12
    const val TYPE_TXT = 16
    const val TYPE_SRV = 33
    const val TYPE_ANY = 255

    const val CLASS_IN = 1
    const val CLASS_ANY = 255

    const val TYPE_FQDN = "_display._tcp.local"
    const val META_FQDN = "_services._dns-sd._udp.local"

    enum class RecordKind {
        META_PTR,
        PTR,
        SRV,
        TXT,
        A
    }

    data class ParsedQuestion(
        val qName: String,
        val lowerName: String,
        val qType: Int,
        val qClass: Int,
        val unicastRequested: Boolean
    )

    data class ParsedQueryPacket(
        val transactionId: Int,
        val questions: List<ParsedQuestion>,
        val anyUnicastRequested: Boolean
    )

    fun normalizeGuid(guid: String): String {
        return guid.trim().removePrefix("{").removeSuffix("}")
    }

    /**
     * Decodes `[MS-MICE]` §2.2.7.1 `SourceFriendlyName` TLV payload (UTF-16LE per spec,
     * with optional UTF-16LE/BE BOM or NUL terminator).
     */
    fun decodeFriendlyName(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val raw = if (bytes.size >= 2 && bytes.size % 2 == 0) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            when {
                b0 == 0xFE && b1 == 0xFF -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                b0 == 0xFF && b1 == 0xFE -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                else -> String(bytes, Charsets.UTF_16LE)
            }
        } else {
            String(bytes, Charsets.UTF_8)
        }
        return raw.removePrefix("\uFEFF").trimEnd('\u0000')
    }

    fun buildHostLabel(serviceName: String, containerGuid: String): String {
        val sanitized = serviceName.lowercase(Locale.US).replace(Regex("[^a-z0-9-]"), "-").trim('-')
        val base = sanitized.ifBlank { "miracast-tablet" }
        val suffix = normalizeGuid(containerGuid).take(6).lowercase(Locale.US)
        return "$base-$suffix".take(48)
    }

    fun parseQueryPacket(data: ByteArray, len: Int): ParsedQueryPacket? {
        if (len < 12) return null
        val transactionId = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if ((flags and 0x8000) != 0) return null // Response packet, ignore
        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        if (qdCount !in 1..32) return null

        val questions = ArrayList<ParsedQuestion>(qdCount)
        var offset = 12
        var anyUnicast = false
        for (q in 0 until qdCount) {
            val decoded = decodeDnsName(data, len, offset) ?: break
            val name = decoded.first
            val nextOff = decoded.second
            if (nextOff + 4 > len) break
            val qType = ((data[nextOff].toInt() and 0xFF) shl 8) or (data[nextOff + 1].toInt() and 0xFF)
            val qClass = ((data[nextOff + 2].toInt() and 0xFF) shl 8) or (data[nextOff + 3].toInt() and 0xFF)
            val qu = (qClass and 0x8000) != 0
            if (qu) anyUnicast = true
            offset = nextOff + 4
            questions.add(
                ParsedQuestion(
                    qName = name,
                    lowerName = name.trimEnd('.').lowercase(Locale.US),
                    qType = qType,
                    qClass = qClass,
                    unicastRequested = qu
                )
            )
        }
        if (questions.isEmpty()) return null
        return ParsedQueryPacket(transactionId, questions, anyUnicast)
    }

    fun matchQuestions(
        questions: List<ParsedQuestion>,
        serviceName: String,
        containerGuid: String
    ): List<ParsedQuestion> {
        val hostLower = "${buildHostLabel(serviceName, containerGuid)}.local".lowercase(Locale.US)
        val instLower = "$serviceName.$TYPE_FQDN".lowercase(Locale.US)
        return questions.filter { q ->
            val clsBase = q.qClass and 0x7FFF
            if (clsBase != CLASS_IN && clsBase != CLASS_ANY) return@filter false
            when (q.lowerName) {
                META_FQDN -> q.qType == TYPE_PTR || q.qType == TYPE_ANY
                TYPE_FQDN -> q.qType == TYPE_PTR || q.qType == TYPE_ANY
                instLower -> q.qType == TYPE_SRV || q.qType == TYPE_TXT || q.qType == TYPE_ANY
                hostLower -> q.qType == TYPE_A || q.qType == TYPE_ANY
                else -> false
            }
        }
    }

    fun buildQueryResponse(
        questions: List<ParsedQuestion>,
        serviceName: String,
        ipv4: ByteArray,
        tcpPort: Int,
        containerGuid: String,
        ttlSeconds: Int,
        transactionId: Int = 0,
        cacheFlush: Boolean = true
    ): ByteArray? {
        val hostLower = "${buildHostLabel(serviceName, containerGuid)}.local".lowercase(Locale.US)
        val instLower = "$serviceName.$TYPE_FQDN".lowercase(Locale.US)
        val answerRecords = LinkedHashSet<RecordKind>()
        val additionalRecords = LinkedHashSet<RecordKind>()

        for (q in questions) {
            val clsBase = q.qClass and 0x7FFF
            if (clsBase != CLASS_IN && clsBase != CLASS_ANY) continue
            when (q.lowerName) {
                META_FQDN -> {
                    if (q.qType == TYPE_PTR || q.qType == TYPE_ANY) {
                        answerRecords.add(RecordKind.META_PTR)
                    }
                }
                TYPE_FQDN -> {
                    if (q.qType == TYPE_PTR || q.qType == TYPE_ANY) {
                        answerRecords.add(RecordKind.PTR)
                        additionalRecords.add(RecordKind.SRV)
                        additionalRecords.add(RecordKind.TXT)
                        additionalRecords.add(RecordKind.A)
                    }
                }
                instLower -> {
                    when (q.qType) {
                        TYPE_SRV -> {
                            answerRecords.add(RecordKind.SRV)
                            additionalRecords.add(RecordKind.TXT)
                            additionalRecords.add(RecordKind.A)
                        }
                        TYPE_TXT -> {
                            answerRecords.add(RecordKind.TXT)
                            additionalRecords.add(RecordKind.SRV)
                            additionalRecords.add(RecordKind.A)
                        }
                        TYPE_ANY -> {
                            answerRecords.add(RecordKind.SRV)
                            answerRecords.add(RecordKind.TXT)
                            additionalRecords.add(RecordKind.A)
                        }
                    }
                }
                hostLower -> {
                    if (q.qType == TYPE_A || q.qType == TYPE_ANY) {
                        answerRecords.add(RecordKind.A)
                    }
                }
            }
        }

        if (answerRecords.isEmpty()) return null
        additionalRecords.removeAll(answerRecords)

        return encodePacket(
            serviceName = serviceName,
            ipv4 = ipv4,
            tcpPort = tcpPort,
            containerGuid = containerGuid,
            answerRecords = answerRecords,
            additionalRecords = additionalRecords,
            ttlSeconds = ttlSeconds,
            transactionId = transactionId,
            cacheFlush = cacheFlush
        )
    }

    fun buildAnnouncementPacket(
        serviceName: String,
        ipv4: ByteArray,
        tcpPort: Int,
        containerGuid: String,
        ttlSeconds: Int = 120,
        includeDnsSdMeta: Boolean = true,
        transactionId: Int = 0,
        cacheFlush: Boolean = true
    ): ByteArray {
        val answers = LinkedHashSet<RecordKind>()
        if (includeDnsSdMeta) answers.add(RecordKind.META_PTR)
        answers.add(RecordKind.PTR)
        answers.add(RecordKind.SRV)
        answers.add(RecordKind.TXT)
        answers.add(RecordKind.A)
        return encodePacket(
            serviceName = serviceName,
            ipv4 = ipv4,
            tcpPort = tcpPort,
            containerGuid = containerGuid,
            answerRecords = answers,
            additionalRecords = emptySet(),
            ttlSeconds = ttlSeconds,
            transactionId = transactionId,
            cacheFlush = cacheFlush
        )
    }

    fun buildGoodbyePacket(
        serviceName: String,
        ipv4: ByteArray,
        tcpPort: Int,
        containerGuid: String
    ): ByteArray {
        val answers = LinkedHashSet<RecordKind>().apply {
            add(RecordKind.PTR)
            add(RecordKind.SRV)
            add(RecordKind.TXT)
            add(RecordKind.A)
        }
        return encodePacket(
            serviceName = serviceName,
            ipv4 = ipv4,
            tcpPort = tcpPort,
            containerGuid = containerGuid,
            answerRecords = answers,
            additionalRecords = emptySet(),
            ttlSeconds = 0,
            transactionId = 0,
            cacheFlush = false
        )
    }

    private fun encodePacket(
        serviceName: String,
        ipv4: ByteArray,
        tcpPort: Int,
        containerGuid: String,
        answerRecords: Set<RecordKind>,
        additionalRecords: Set<RecordKind>,
        ttlSeconds: Int,
        transactionId: Int,
        cacheFlush: Boolean
    ): ByteArray {
        require(ipv4.size == 4) { "IPv4 address must be 4 bytes" }
        val hostFqdn = "${buildHostLabel(serviceName, containerGuid)}.local"
        val instanceFqdn = "$serviceName.$TYPE_FQDN"
        val cleanGuid = normalizeGuid(containerGuid)
        val ptrTxtTtl = if (ttlSeconds == 0) 0 else if (cacheFlush) 4500 else ttlSeconds

        val out = ByteArrayOutputStream(512)
        // Header: ID, Flags=0x8400 (Response + Authoritative), QD=0, AN, NS=0, AR
        writeU16(out, transactionId)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, answerRecords.size)
        writeU16(out, 0)
        writeU16(out, additionalRecords.size)

        fun emit(kind: RecordKind) {
            when (kind) {
                RecordKind.META_PTR -> writePtrRecord(out, META_FQDN, TYPE_FQDN, ptrTxtTtl)
                RecordKind.PTR -> writePtrRecord(out, TYPE_FQDN, instanceFqdn, ptrTxtTtl)
                RecordKind.SRV -> writeSrvRecord(out, instanceFqdn, tcpPort, hostFqdn, ttlSeconds, cacheFlush)
                RecordKind.TXT -> writeTxtRecord(out, instanceFqdn, "container_id={$cleanGuid}", ptrTxtTtl, cacheFlush)
                RecordKind.A -> writeARecord(out, hostFqdn, ipv4, ttlSeconds, cacheFlush)
            }
        }

        for (kind in answerRecords) emit(kind)
        for (kind in additionalRecords) emit(kind)
        return out.toByteArray()
    }

    private fun writePtrRecord(out: ByteArrayOutputStream, owner: String, target: String, ttl: Int) {
        val rdata = ByteArrayOutputStream().also { writeDnsName(it, target) }.toByteArray()
        writeDnsName(out, owner)
        writeU16(out, TYPE_PTR)
        writeU16(out, CLASS_IN) // PTR is a shared record (no cache-flush bit)
        writeU32(out, ttl)
        writeU16(out, rdata.size)
        out.write(rdata)
    }

    private fun writeSrvRecord(
        out: ByteArrayOutputStream,
        owner: String,
        port: Int,
        target: String,
        ttl: Int,
        cacheFlush: Boolean
    ) {
        val rdata = ByteArrayOutputStream().also {
            writeU16(it, 0)
            writeU16(it, 0)
            writeU16(it, port)
            writeDnsName(it, target)
        }.toByteArray()
        writeDnsName(out, owner)
        writeU16(out, TYPE_SRV)
        writeU16(out, if (cacheFlush) 0x8001 else 0x0001)
        writeU32(out, ttl)
        writeU16(out, rdata.size)
        out.write(rdata)
    }

    private fun writeTxtRecord(
        out: ByteArrayOutputStream,
        owner: String,
        txt: String,
        ttl: Int,
        cacheFlush: Boolean
    ) {
        val txtBytes = txt.toByteArray(Charsets.UTF_8)
        val segLen = txtBytes.size.coerceAtMost(255)
        writeDnsName(out, owner)
        writeU16(out, TYPE_TXT)
        writeU16(out, if (cacheFlush) 0x8001 else 0x0001)
        writeU32(out, ttl)
        writeU16(out, 1 + segLen)
        out.write(segLen)
        out.write(txtBytes, 0, segLen)
    }

    private fun writeARecord(
        out: ByteArrayOutputStream,
        owner: String,
        ipv4: ByteArray,
        ttl: Int,
        cacheFlush: Boolean
    ) {
        writeDnsName(out, owner)
        writeU16(out, TYPE_A)
        writeU16(out, if (cacheFlush) 0x8001 else 0x0001)
        writeU32(out, ttl)
        writeU16(out, 4)
        out.write(ipv4, 0, 4)
    }

    private fun writeDnsName(out: ByteArrayOutputStream, fqdn: String) {
        for (label in fqdn.trimEnd('.').split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            val n = bytes.size.coerceAtMost(63)
            out.write(n)
            out.write(bytes, 0, n)
        }
        out.write(0)
    }

    fun decodeDnsName(buf: ByteArray, len: Int, startOff: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var pos = startOff
        var nextOff = -1
        var hops = 0
        while (pos < len && hops < 32) {
            val l = buf[pos].toInt() and 0xFF
            if (l == 0) {
                if (nextOff < 0) nextOff = pos + 1
                return sb.toString() to nextOff
            }
            if ((l and 0xC0) == 0xC0) {
                if (pos + 1 >= len) return null
                if (nextOff < 0) nextOff = pos + 2
                pos = ((l and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                hops++
                continue
            }
            pos++
            if (pos + l > len) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(buf, pos, l, Charsets.UTF_8))
            pos += l
            hops++
        }
        return null
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}

