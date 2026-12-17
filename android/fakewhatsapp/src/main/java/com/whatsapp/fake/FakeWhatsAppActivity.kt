package com.whatsapp.fake

import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Debug-only fake WhatsApp app (package com.whatsapp.fake) for end-to-end emulator testing.
 * Accepts https://wa.me/<digits>?text=<encoded>, fills `id/entry`, exposes `id/send`, moves
 * the text to `id/message_text` when Send is tapped, and records every send in SharedPreferences.
 */
class FakeWhatsAppActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_fake_whatsapp)

        val header = findViewById<TextView>(R.id.chat_header)
        val bubble = findViewById<TextView>(R.id.message_text)
        val entry = findViewById<EditText>(R.id.entry)
        val sendBtn = findViewById<Button>(R.id.send)

        val uri = intent?.data
        val phone = uri?.pathSegments?.firstOrNull().orEmpty()
        val text = uri?.getQueryParameter("text").orEmpty()

        header.text = if (phone.isNotEmpty()) "+$phone" else "Fake WhatsApp"
        entry.setText(text)

        sendBtn.setOnClickListener {
            val outgoing = entry.text?.toString().orEmpty()
            if (outgoing.isNotEmpty()) {
                bubble.text = outgoing
                entry.setText("")
                val prefs = getSharedPreferences("fake_wa_log", Context.MODE_PRIVATE)
                val count = prefs.getInt("send_count", 0) + 1
                prefs.edit()
                    .putInt("send_count", count)
                    .putString("last_phone", phone)
                    .putString("last_body", outgoing)
                    .apply()
            }
        }
    }
}
