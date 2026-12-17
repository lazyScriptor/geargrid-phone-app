package live.geargrid.phone.whatsapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import java.net.URLEncoder

/**
 * Transparent trampoline activity that wakes the screen (when unlocked — never bypasses a secure
 * lock screen) and opens https://wa.me/<digits>?text=<encoded> targeted to a specific WhatsApp
 * package (com.whatsapp.w4b or com.whatsapp).
 */
class WhatsAppLauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }

        val targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty()
        val toDigits = intent.getStringExtra(EXTRA_TO_DIGITS).orEmpty().filter { it.isDigit() }
        val body = intent.getStringExtra(EXTRA_BODY).orEmpty()

        if (targetPackage.isNotBlank() && toDigits.isNotBlank()) {
            val encoded = URLEncoder.encode(body, "UTF-8")
            val uri = Uri.parse("https://wa.me/$toDigits?text=$encoded")
            val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(targetPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            runCatching { startActivity(viewIntent) }
        }
        finish()
    }

    companion object {
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val EXTRA_TO_DIGITS = "to_digits"
        const val EXTRA_BODY = "body"

        fun launch(context: Context, targetPackage: String, toPhone: String, body: String) {
            val intent = Intent(context.applicationContext, WhatsAppLauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
                putExtra(EXTRA_TO_DIGITS, toPhone.filter { it.isDigit() })
                putExtra(EXTRA_BODY, body)
            }
            context.applicationContext.startActivity(intent)
        }
    }
}
