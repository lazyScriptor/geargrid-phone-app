package live.geargrid.phone.whatsapp

import java.text.Normalizer

/**
 * Single-file selector table for WhatsApp & WhatsApp Business UI automation.
 * When a WhatsApp update changes view IDs or button labels, update this file only.
 */
object WhatsAppSelectors {

    const val CHECKED_BUSINESS_VERSION = "2.24.25"
    const val CHECKED_PERSONAL_VERSION = "2.24.25"

    const val PKG_BUSINESS = "com.whatsapp.w4b"
    const val PKG_PERSONAL = "com.whatsapp"
    const val PKG_FAKE = "com.whatsapp.fake"

    val SUPPORTED_PACKAGES = setOf(PKG_BUSINESS, PKG_PERSONAL)

    /** View ID suffixes (prefixed with "<packageName>:id/"). */
    val ENTRY_ID_SUFFIXES = listOf("entry", "message_input")
    val SEND_ID_SUFFIXES = listOf("send", "send_button")
    val OUTGOING_BUBBLE_ID_SUFFIXES = listOf("message_text", "conversation_row_text")
    val DIALOG_MESSAGE_IDS = listOf("android:id/message")
    val DIALOG_DISMISS_IDS = listOf("android:id/button1", "android:id/button2", "android:id/button3")

    /** Send button content descriptions in English, Sinhala and Tamil. */
    val SEND_CONTENT_DESCRIPTIONS = setOf(
        "send",
        "යවන්න",
        "அனுப்பு",
        "அனுப்புக"
    )

    val DIALOG_OK_LABELS = setOf(
        "ok",
        "okay",
        "cancel",
        "close",
        "හරි",
        "වසන්න",
        "சரி",
        "மூடு"
    )

    val NOT_ON_WHATSAPP_PHRASES = listOf(
        "phone number shared via url is invalid",
        "isn't on whatsapp",
        "is not on whatsapp",
        "not on whatsapp",
        "whatsapp හි නැත",
        "whatsapp இல் இல்லை"
    )

    val NEEDS_ATTENTION_PHRASES = listOf(
        "update whatsapp",
        "this version of whatsapp became obsolete",
        "verify your phone",
        "verify your number",
        "restore backup",
        "account is not allowed to use whatsapp",
        "banned from using whatsapp",
        "agree and continue"
    )

    fun normalizeText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun isEntryId(viewId: String?, pkg: String): Boolean {
        val id = viewId?.lowercase() ?: return false
        return ENTRY_ID_SUFFIXES.any { id == "${pkg.lowercase()}:id/$it" }
    }

    fun isSendId(viewId: String?, pkg: String): Boolean {
        val id = viewId?.lowercase() ?: return false
        return SEND_ID_SUFFIXES.any { id == "${pkg.lowercase()}:id/$it" }
    }

    fun isOutgoingBubbleId(viewId: String?, pkg: String): Boolean {
        val id = viewId?.lowercase() ?: return false
        return OUTGOING_BUBBLE_ID_SUFFIXES.any { id == "${pkg.lowercase()}:id/$it" }
    }

    fun isSendContentDesc(desc: String?): Boolean {
        val normalized = normalizeText(desc).lowercase()
        return normalized.isNotEmpty() && normalized in SEND_CONTENT_DESCRIPTIONS
    }
}
