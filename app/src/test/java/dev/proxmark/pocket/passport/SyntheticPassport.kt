package dev.proxmark.pocket.passport

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/*
 * Fabricated documents of the ICAO specimen state "Utopia", built in code. No
 * real person, document or key is involved.
 */
internal object SyntheticPassport {
    const val LINE1 = "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<"
    const val LINE2 = "L898902C36UTO7408122F1204159ZE184226B<<<<<10"

    /** A self-signed certificate made for these tests. */
    private const val CERTIFICATE =
        "MIIDhzCCAm+gAwIBAgIEWhfA3jANBgkqhkiG9w0BAQsFADBbMQswCQYDVQQGEwJVVDEoMCYGA1UECgwfVXRvcGlhIE1pbmlzdHJ5IG9mIHRoZSBJbnRlcmlvcjEiMCAGA1UEAwwZVXRvcGlhIERvY3VtZW50IFNpZ25lciAwMTAeFw0yNjEyMjgwMTM1NTdaFw0zNjEyMjUwMTM1NTdaMFsxCzAJBgNVBAYTAlVUMSgwJgYDVQQKDB9VdG9waWEgTWluaXN0cnkgb2YgdGhlIEludGVyaW9yMSIwIAYDVQQDDBlVdG9waWEgRG9jdW1lbnQgU2lnbmVyIDAxMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAvR/OsGe8EF6xrjDpY6fYlbDPi8QnQjFkZ+BXTklXzKT2xPYNXyxj0xGZ13+5REMa3IQwyqU0ogik21Sv8fiICWBB5r9OueSjujcZXANW4nWvrtyqY3bPUKKS6PDGKqQX6shn2ep5cBQ2LoFTNDDwVSGC3anc7XM8T9QjtDRid12SHqET5foqj3M8phRYaEFp458jKUYU3+N5278ZUhjVuU8XPLZK5SMI5Cz9/lQm7RUFvEqptc3RoAf3GgsvAqtuJ7wHBJxgdthCdL8ckeOTuXLVkH+NU9hAbJypPtVHpKMJg8o5NBW2DSfeLYo2wyFhV8WpSJcjQtxNs8A/M2clZwIDAQABo1MwUTAdBgNVHQ4EFgQUOEZwxmibDKOL0bubNtbFtsT4MAUwHwYDVR0jBBgwFoAUOEZwxmibDKOL0bubNtbFtsT4MAUwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0BAQsFAAOCAQEAPlO0X6OFkUuZdzp5Uc8D7HEcb3AlP41hEORJTc2NRyg+h9BZ3lemp2EvZ7VAS3m5ZjbqGMtS5/0giQlP7py3qTDRvt2vA7CM1RfTZwHVAgvPTR5aV7825/nVKP2gARSM7F3sdS8LEVLHBk2jyBwhTHLZ9Pdb8sdQjraQlTgDJAJ/nGcpjPsa38QhlF80/fQ3PxpmZTzcwdprI0u39VVO3qCNKXKCEZSpRVhtEaCR0N7bynkdg+0cO7LrpSZ8iza1K09/Zj3B99V6qxF1qh6hiXHi92S0CHJH0hUqraaW6+cIFEt5de6DDf1mPcrp/RtILmRq8PV+wPU8iZCSJxwyGA=="

    /** A 105x135 drawing, JPEG 2000, as most passports store the portrait. */
    private const val PORTRAIT =
        "AAAADGpQICANCocKAAAAFGZ0eXBqcDIgAAAAAGpwMiAAAAAtanAyaAAAABZpaGRyAAAAhwAAAGkAAwcHAAAAAAAPY29scgEAAAAAABAAAAPqanAyY/9P/1EALwAAAAAAaQAAAIcAAAAAAAAAAAAAAGkAAACHAAAAAAAAAAAAAwcBAQcBAQcBAf9SAAwAAAABAAUEBAAB/1wAE0BASEhQSEhQSEhQSEhQSEhQ/2QAJQABQ3JlYXRlZCBieSBPcGVuSlBFRyB2ZXJzaW9uIDIuNS40/5AACgAAAAADYwAB/5PPmIAT/zu3uCJXa0O1StB42hqcz6SYFALaF2AYG2ihHw+WGO1wrjbtr8+YgBQAe9WRpaw26WG957eDuQnHzCo+YTHzBx9ZbK727dr+wvsdsfKxLke8v9QemnIAPa0zx8wyHxi4fKJAH1lh2gQ2mBNVZgovHa+cx2ddlOJvwcIJxFRW1ockMb7HzDIfGLh8YgAjKI6jCkFcDEHrlb8jqINYMngb7uHjAx5u6CFPRguex8ZGPjHR8Y04vOZgWTJaowDy3KHBlgcw2UEBRul6TzaR9DaIv/1YTwnpVxxRcy2bU8/ApcfGTj4hkPhNOLzmYaMhQxwoeJYXsuMyHh2+k0EBRVe0fWA47avbfjnaF3s8TYzL2+KMw2HHxEo+MhD4DDiSIkbNBZfWW+vzjzP9YFJIHUtTwf7C2MAthCw3gNH8fGw52h0UsmGmKi7+TXDHwJR8B8fCgIhkiMoYCaDsvLX4O1iIsq3B+IweNl3eDKNa58X6+jrvNYmRYzTG2g2Mo2iPfQrG4dPHwIR8KMONiGSK7M4o7saCP9yC3ImfZ4wehnbWptBvOixTImaD8boxiFhrD60DCy9blCRszsfCtHjIdPCUrXsXb1bvSN5niL38uJSAxsBETTl2jB6GZ354kH+RaWEJiY9/iS+9zpLVZBhgM+gmx1yM+PKgzlgGshx8JGJ4rT76PcrpFgTh7aXFn35wbOJUTMnai3pP7vk8q/itg2etd857y1eYlqzDAWPZANcXhkbfQlRwXMcqRyhCqM5YB2jA31nL/WxwvzzSIDMTC+qyydqLemATwe/Z4oB4EykBM8g2DrLY6TzgV1XHHx1I1OAiqIJ3MCZQmo72KYrMymAMU0XE8bMwdpkRCgUpOlO6463x8dVYbcDyDq0l5W5TOy/3cfAa3IedzFOF2M1VwbTOX7Mwqh3wCkeX8BAALCwejZ8G7mVjCH6LBLn6oSZL8K92XqqioHKTmjlhdbc8O+rx1A66pGxypbKpruPL3Hx5ZPIOrSXlblTZTiBo4l4zBbvdULYJ0i3Moba4yEfbozCqHe6I7X7wD/9sVGZ1BB3PvIXlkENG+ab0OSbtS1C048oMePD0OvphUCVP/MuErKGS9vpf8A//bQ9xJQGY1nQ3O8a+/9k="

    fun tlv(tag: Int, vararg values: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (tag > 0xFF) out.write(tag shr 8)
        out.write(tag and 0xFF)
        val length = values.sumOf { it.size }
        when {
            length < 0x80 -> out.write(length)
            length < 0x100 -> { out.write(0x81); out.write(length) }
            else -> { out.write(0x82); out.write(length shr 8); out.write(length and 0xFF) }
        }
        values.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun text(tag: Int, value: String) = tlv(tag, value.toByteArray())
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (part in parts.drop(2)) {
            var shift = 56
            while (shift > 0 && part shr shift == 0L) shift -= 7
            while (shift > 0) {
                out.write(((part shr shift) and 0x7F).toInt() or 0x80)
                shift -= 7
            }
            out.write((part and 0x7F).toInt())
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun integer(value: Int) = tlv(0x02, bytes(value))

    private fun image(data: ByteArray) =
        tlv(0x75, tlv(0x7F61, integer(1), tlv(0x7F60, tlv(0xA1, tlv(0x81, bytes(2))), tlv(0x5F2E, ByteArray(46), data))))

    private fun sod(files: Map<String, ByteArray>, digestAlgorithms: ByteArray?): ByteArray {
        val sha256 = tlv(0x30, oid("2.16.840.1.101.3.4.2.1"))
        val hashes = files.keys.filter { it.startsWith("EF_DG") }.map { name ->
            tlv(0x30, integer(name.removePrefix("EF_DG").toInt()), tlv(0x04, MessageDigest.getInstance("SHA-256").digest(files.getValue(name))))
        }
        val security = tlv(0x30, integer(0), sha256, tlv(0x30, *hashes.toTypedArray()))
        val signer = tlv(
            0x30, integer(1), tlv(0x30), sha256,
            tlv(0x30, oid("1.2.840.113549.1.1.11")), tlv(0x04, ByteArray(16))
        )
        val signed = tlv(
            0x30, integer(3), tlv(0x31, digestAlgorithms ?: sha256),
            tlv(0x30, oid("2.23.136.1.1.1"), tlv(0xA0, tlv(0x04, security))),
            tlv(0xA0, Base64.getDecoder().decode(CERTIFICATE)), tlv(0x31, signer)
        )
        return tlv(0x77, tlv(0x30, oid("1.2.840.113549.1.7.2"), tlv(0xA0, signed)))
    }

    /** [digestAlgorithms] replaces the digest list of EF_SOD, to build a malformed one. */
    fun files(digestAlgorithms: ByteArray? = null): Map<String, ByteArray> {
        val files = linkedMapOf(
            "EF_DG1" to tlv(0x61, text(0x5F1F, LINE1 + LINE2)),
            "EF_DG2" to image(Base64.getDecoder().decode(PORTRAIT)),
            "EF_DG11" to tlv(
                0x6B, tlv(0x5C, bytes(0x5F, 0x0E, 0x5F, 0x10, 0x5F, 0x11, 0x5F, 0x2B, 0x5F, 0x42, 0x5F, 0x13)), text(0x5F0E, "ERIKSSON<<ANNA<MARIA"), text(0x5F10, "19740812-1234"), text(0x5F11, "STOCKHOLM<SWEDEN"),
                text(0x5F2B, "19740812"), text(0x5F42, "STORGATAN<12<<11122<STOCKHOLM"), text(0x5F13, "ENGINEER")
            ),
            "EF_DG12" to tlv(0x6C, tlv(0x5C, bytes(0x5F, 0x19, 0x5F, 0x26, 0x5F, 0x1B)), text(0x5F19, "UTOPIA PASSPORT AGENCY"), text(0x5F26, "20200401"), text(0x5F1B, "NONE")),
            "EF_DG14" to tlv(
                0x6E, tlv(
                    0x31, tlv(0x30, oid("0.4.0.127.0.7.2.2.4.2.2"), integer(2), integer(13)),
                    tlv(0x30, oid("2.23.136.1.1.5"), integer(1))
                )
            )
        )
        files["EF_COM"] = tlv(
            0x60, text(0x5F01, "0107"), text(0x5F36, "040000"),
            tlv(0x5C, bytes(0x61, 0x75, 0x63, 0x6B, 0x6C, 0x6E))
        )
        files["EF_SOD"] = sod(files, digestAlgorithms)
        return files
    }

    fun write(dir: File, files: Map<String, ByteArray> = files()): File {
        dir.mkdirs()
        files.forEach { (name, data) -> File(dir, "$name.bin").writeBytes(data) }
        return dir
    }
}
