package org.matrix.TEESimulator.pki

import java.nio.charset.StandardCharsets
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import org.bouncycastle.asn1.ASN1OctetString

/**
 * The device identity a keybox states in its RKP provisioning record.
 *
 * A keybox issued by Google's remote key provisioning service carries the extension
 * `1.3.6.1.4.1.11129.2.1.30`. Its CBOR map holds the manufacturer under key 3 and, when the
 * issuance was approved against a build, the build fingerprint under key 5.4. A factory keybox
 * carries no such record, and a refused issuance carries a verdict without a fingerprint.
 */
data class KeyboxProvisioning(val manufacturer: String?, val fingerprint: String?) {

    /**
     * The identity fields this record can state. A fingerprint is
     * `brand/product/device:release/id/incremental:type/tags`, so its first three components are
     * the only ones a keybox can supply; the model is not part of it.
     */
    val ids: Map<String, String> = buildMap {
        manufacturer?.let { put("manufacturer", it) }
        val head = fingerprint?.substringBefore(':')?.split('/').orEmpty()
        if (head.size == 3 && head.none { it.isBlank() }) {
            put("brand", head[0])
            put("product", head[1])
            put("device", head[2])
        }
    }

    fun isEmpty(): Boolean = ids.isEmpty()

    companion object {
        const val OID = "1.3.6.1.4.1.11129.2.1.30"

        /** The first certificate in [certificates] that carries a readable provisioning record. */
        fun read(certificates: List<Certificate>): KeyboxProvisioning? {
            for (certificate in certificates) {
                val x509 = certificate as? X509Certificate ?: continue
                val raw = runCatching { x509.getExtensionValue(OID) }.getOrNull() ?: continue
                val cbor =
                    runCatching { ASN1OctetString.getInstance(raw).octets }.getOrNull() ?: continue
                val decoded =
                    runCatching { CborReader.decode(cbor) as? Map<*, *> }.getOrNull() ?: continue
                val manufacturer =
                    (decoded[3L] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val device = decoded[5L] as? Map<*, *>
                val fingerprint =
                    (device?.get(4L) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                if (manufacturer != null || fingerprint != null) {
                    return KeyboxProvisioning(manufacturer, fingerprint)
                }
            }
            return null
        }
    }
}

/**
 * A deliberately small CBOR reader for the provisioning extension.
 *
 * The extension is a definite-length map of integers, text and one nested map. Supporting only
 * those types, plus arrays and byte strings for tolerance, keeps this off the certificate path's
 * BouncyCastle dependency and makes malformed input fail closed instead of allocating.
 */
internal object CborReader {
    fun decode(bytes: ByteArray): Any? = Reader(bytes).read()

    private class Reader(private val bytes: ByteArray) {
        private var offset = 0

        fun read(): Any? {
            val initial = u8()
            val major = initial ushr 5
            val additional = initial and 0x1f
            if (major == 7) return readSimple(additional)
            val length = readLength(additional)
            return when (major) {
                0 -> length
                1 -> -1L - length
                2 -> readBytes(length.toInt())
                3 -> String(readBytes(length.toInt()), StandardCharsets.UTF_8)
                4 -> List(length.toInt()) { read() }
                5 ->
                    buildMap {
                        repeat(length.toInt()) {
                            val key = read()
                            val value = read()
                            if (key is Long) put(key, value)
                            else if (key is Int) put(key.toLong(), value)
                        }
                    }
                6 -> read() // tags wrap a value; the provisioning record does not need the tag
                else -> null
            }
        }

        private fun readLength(additional: Int): Long =
            when {
                additional < 24 -> additional.toLong()
                additional == 24 -> u8().toLong()
                additional == 25 -> readUnsigned(2)
                additional == 26 -> readUnsigned(4)
                additional == 27 -> readUnsigned(8)
                additional == 31 -> readIndefiniteLength()
                else -> throw IllegalArgumentException("unsupported CBOR length $additional")
            }

        private fun readIndefiniteLength(): Long {
            // Only used for arrays/maps/strings. The provisioning map is definite; this keeps a
            // malformed or future record from looping forever.
            throw IllegalArgumentException("indefinite-length CBOR is not supported")
        }

        private fun readUnsigned(count: Int): Long {
            var value = 0L
            repeat(count) { value = (value shl 8) or u8().toLong() }
            return value
        }

        private fun readBytes(count: Int): ByteArray {
            if (count < 0 || offset + count > bytes.size) {
                throw IllegalArgumentException("truncated CBOR value")
            }
            return bytes.copyOfRange(offset, offset + count).also { offset += count }
        }

        private fun u8(): Int {
            if (offset >= bytes.size) throw IllegalArgumentException("truncated CBOR value")
            return bytes[offset++].toInt() and 0xff
        }

        private fun readSimple(value: Int): Any? =
            when (value) {
                20 -> false
                21 -> true
                22, 23 -> null
                24 -> u8()
                25 -> readUnsigned(2)
                26 -> readUnsigned(4)
                27 -> readUnsigned(8)
                else -> null
            }
    }
}
