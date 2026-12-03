package org.matrix.TEESimulator.attestation

import java.nio.charset.StandardCharsets
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1TaggedObject
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERTaggedObject
import org.matrix.TEESimulator.config.ConfigurationManager
import org.matrix.TEESimulator.logging.SystemLogger
import org.matrix.TEESimulator.pki.KeyBox
import org.matrix.TEESimulator.pki.KeyBoxManager
import org.matrix.TEESimulator.pki.KeyboxProvisioning

/**
 * Applies the device identity a keybox states to the attestation record of the apps in
 * `target.txt`.
 *
 * This is deliberately an attestation-record operation, not a system-property write. A keybox
 * provisioned for a Nothing phone states `manufacturer=Nothing` in its provisioning extension;
 * rewriting `ATTESTATION_ID_MANUFACTURER` here makes the record agree with the keybox that signs
 * it, while `ro.product.manufacturer` and every HAL outside the target scope keep the real device
 * identity. The camera crash caused by a global manufacturer write cannot recur through this path.
 *
 * Identity tags are replaced only when the caller requested them. A tag that the caller did not ask
 * for is not added: that would change what the attestation says the caller requested.
 */
object AttestationIdentity {

    data class Values(
        val brand: String?,
        val device: String?,
        val product: String?,
        val manufacturer: String?,
    ) {
        fun isEmpty(): Boolean =
            brand == null && device == null && product == null && manufacturer == null
    }

    private val TAG_VALUES =
        listOf(
            AttestationConstants.TAG_ATTESTATION_ID_BRAND to "brand",
            AttestationConstants.TAG_ATTESTATION_ID_DEVICE to "device",
            AttestationConstants.TAG_ATTESTATION_ID_PRODUCT to "product",
            AttestationConstants.TAG_ATTESTATION_ID_MANUFACTURER to "manufacturer",
        )

    /** The identity stated by the keybox selected for [uid], or null when it states none. */
    fun valuesForUid(uid: Int): Values? =
        valuesForKeyboxFile(ConfigurationManager.getKeyboxFileForUid(uid))

    /** The identity stated by [keybox]'s provisioning record, or null. */
    fun valuesForKeybox(keybox: KeyBox): Values? =
        KeyboxProvisioning.read(keybox.certificates)?.toValues()

    private fun valuesForKeyboxFile(fileName: String): Values? =
        KeyBoxManager.getProvisioning(fileName)?.toValues()

    private fun KeyboxProvisioning.toValues(): Values? =
        Values(
            brand = ids["brand"],
            device = ids["device"],
            product = ids["product"],
            manufacturer = ids["manufacturer"],
        ).takeUnless { it.isEmpty() }

    /**
     * Returns [params] with the requested identity tags replaced by [values]. Fields the caller did
     * not request (null) stay absent; fields the keybox does not state stay as requested.
     */
    fun applyTo(params: KeyMintAttestation, uid: Int): KeyMintAttestation {
        val values = valuesForUid(uid) ?: return params
        val brand = replace(params.brand, values.brand)
        val device = replace(params.device, values.device)
        val product = replace(params.product, values.product)
        val manufacturer = replace(params.manufacturer, values.manufacturer)
        if (
            brand === params.brand &&
                device === params.device &&
                product === params.product &&
                manufacturer === params.manufacturer
        ) {
            return params
        }
        logReplacement(uid, "generated", values)
        return params.copy(
            brand = brand,
            device = device,
            product = product,
            manufacturer = manufacturer,
        )
    }

    /**
     * Replaces identity tags already present in an authorization list. Returns true when at least
     * one tag was rewritten. The list is mutated in place.
     */
    fun replaceInAuthorizationList(
        list: MutableMap<Int, ASN1TaggedObject>,
        values: Values,
        uid: Int,
        mode: String,
    ): Boolean {
        var changed = false
        for ((tag, field) in TAG_VALUES) {
            val requested = list[tag] ?: continue
            val replacement = valueFor(field, values) ?: continue
            val old =
                runCatching {
                        ASN1OctetString.getInstance(requested.baseObject)
                            .octets
                            .toString(StandardCharsets.UTF_8)
                    }
                    .getOrNull()
            if (old == replacement) continue
            list[tag] = DERTaggedObject(true, tag, DEROctetString(replacement.toByteArray()))
            changed = true
            SystemLogger.info(
                "Attestation identity ($mode): uid=$uid tag=$tag '$old' -> '$replacement' " +
                    "from the keybox provisioning record"
            )
        }
        return changed
    }

    private fun replace(original: ByteArray?, replacement: String?): ByteArray? {
        if (original == null || replacement == null) return original
        val current = original.toString(StandardCharsets.UTF_8)
        return if (current == replacement) original else replacement.toByteArray()
    }

    private fun valueFor(field: String, values: Values): String? =
        when (field) {
            "brand" -> values.brand
            "device" -> values.device
            "product" -> values.product
            "manufacturer" -> values.manufacturer
            else -> null
        }

    private fun logReplacement(uid: Int, mode: String, values: Values) {
        SystemLogger.info(
            "Attestation identity ($mode): uid=$uid " +
                "brand=${values.brand ?: "-"} device=${values.device ?: "-"} " +
                "product=${values.product ?: "-"} manufacturer=${values.manufacturer ?: "-"} " +
                "from the keybox provisioning record"
        )
    }
}
