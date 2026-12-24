package com.cxfcxf.mirror.discovery

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Encodes an unsolicited mDNS response (RFC 6762 section 8.3) describing one service. */
internal object MdnsAnnouncement {
    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
    private const val TYPE_NSEC = 47
    private const val CLASS_IN = 1
    private const val CLASS_IN_FLUSH = 0x8001 // unique record: replaces what the receiver cached

    /** [type] and [host] are dotted names; [instance] is a single label and may contain dots. */
    fun encode(
        instance: String, type: String, host: String,
        port: Int, txt: ByteArray, ipv4: ByteArray, ttl: Int,
    ): ByteArray {
        val typeName = name(labels(type))
        val instanceName = name(listOf(instance) + labels(type))
        val hostName = name(labels(host))
        return bytes {
            writeShort(0)
            writeShort(0x8400) // authoritative response
            writeShort(0)
            writeShort(5)
            writeShort(0)
            writeShort(0)
            record(typeName, TYPE_PTR, CLASS_IN, ttl, instanceName)
            record(instanceName, TYPE_SRV, CLASS_IN_FLUSH, ttl, bytes {
                writeShort(0)
                writeShort(0)
                writeShort(port)
                write(hostName)
            })
            record(instanceName, TYPE_TXT, CLASS_IN_FLUSH, ttl, txt)
            record(hostName, TYPE_A, CLASS_IN_FLUSH, ttl, ipv4)
            // "this host only has an A record", so senders don't wait for an IPv6 address
            record(hostName, TYPE_NSEC, CLASS_IN_FLUSH, ttl, bytes {
                write(hostName)
                writeByte(0) // window 0
                writeByte(1) // bitmap length
                writeByte(0x80 shr TYPE_A)
            })
        }
    }

    private fun DataOutputStream.record(name: ByteArray, type: Int, cls: Int, ttl: Int, data: ByteArray) {
        write(name)
        writeShort(type)
        writeShort(cls)
        writeInt(ttl)
        writeShort(data.size)
        write(data)
    }

    private fun labels(dotted: String) = dotted.split('.').filter { it.isNotEmpty() }

    private fun name(labels: List<String>) = bytes {
        labels.forEach {
            val raw = it.toByteArray(Charsets.UTF_8)
            require(raw.size in 1..63) { "Invalid DNS label: $it" }
            writeByte(raw.size)
            write(raw)
        }
        writeByte(0)
    }

    private inline fun bytes(block: DataOutputStream.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).block()
        return out.toByteArray()
    }
}
