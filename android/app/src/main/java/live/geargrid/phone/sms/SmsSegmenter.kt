package live.geargrid.phone.sms

/**
 * Pure SMS encoding & segmentation helper matching GSM 03.38 (160/153) and UCS-2 (70/67) rules.
 * Used for Sinhala/Tamil UCS-2 splitting and unit testing without Android framework dependencies.
 */
object SmsSegmenter {

    enum class Encoding { GSM7, UCS2 }

    private const val GSM7_BASIC =
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val GSM7_EXTENDED = "^{}\\[~]|€"

    fun detectEncoding(text: String): Encoding {
        for (ch in text) {
            if (ch !in GSM7_BASIC && ch !in GSM7_EXTENDED) return Encoding.UCS2
        }
        return Encoding.GSM7
    }

    /** Counts septets for GSM-7 (extended chars take 2 septets) or UTF-16 code units for UCS-2. */
    fun unitLength(text: String, encoding: Encoding = detectEncoding(text)): Int {
        if (encoding == Encoding.UCS2) return text.length
        var count = 0
        for (ch in text) {
            count += if (ch in GSM7_EXTENDED) 2 else 1
        }
        return count
    }

    fun segmentCount(text: String): Int {
        if (text.isEmpty()) return 1
        val enc = detectEncoding(text)
        val len = unitLength(text, enc)
        return when (enc) {
            Encoding.GSM7 -> if (len <= 160) 1 else (len + 152) / 153
            Encoding.UCS2 -> if (len <= 70) 1 else (len + 66) / 67
        }
    }

    /** Splits text into SMS parts respecting GSM-7 (160/153) or UCS-2 (70/67) boundaries. */
    fun split(text: String): List<String> {
        if (text.isEmpty()) return listOf("")
        val enc = detectEncoding(text)
        if (enc == Encoding.UCS2) {
            if (text.length <= 70) return listOf(text)
            val parts = mutableListOf<String>()
            var idx = 0
            while (idx < text.length) {
                var end = (idx + 67).coerceAtMost(text.length)
                // Do not split a surrogate pair in half.
                if (end < text.length && Character.isHighSurrogate(text[end - 1])) {
                    end -= 1
                }
                parts.add(text.substring(idx, end))
                idx = end
            }
            return parts
        }
        val totalUnits = unitLength(text, Encoding.GSM7)
        if (totalUnits <= 160) return listOf(text)
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        var currentUnits = 0
        for (ch in text) {
            val w = if (ch in GSM7_EXTENDED) 2 else 1
            if (currentUnits + w > 153) {
                parts.add(sb.toString())
                sb.setLength(0)
                currentUnits = 0
            }
            sb.append(ch)
            currentUnits += w
        }
        if (sb.isNotEmpty()) parts.add(sb.toString())
        return parts
    }
}
