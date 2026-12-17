# Vivo Phone — Manual WhatsApp Sender Device Test Script

Complete this checklist on the real Vivo shop phone using **your own second mobile number** before enabling WhatsApp reminders for customers.

## Device & WhatsApp Details (fill in during testing)
- **Phone model:** *(e.g. Vivo Y18 / Y28)*
- **Android version / OS skin:** *(e.g. Android 14 / Funtouch OS 14)*
- **WhatsApp Business (`com.whatsapp.w4b`) version:** *(shown in Settings → Messaging → WhatsApp)*
- **Personal WhatsApp (`com.whatsapp`) version:** *(shown in Settings → Messaging → WhatsApp)*
- **Vivo App Clone warning shown?** *(Yes / No — only official Business & Personal are supported)*
- **Test recipient number (owner's second number):** *(never a real customer)*
- **APK build / GitHub run:**
- **Tested by / Date:**

---

## 1. Setup Checklist (Settings → Messaging → WhatsApp)
- [ ] In GearGrid Web → Device Console, grant **`whatsapp_sender`** capability to this phone and tick the one-time risk acknowledgement in **Automations → Settings / Mode**.
- [ ] On the phone, open **Settings → Messaging → WhatsApp**:
  - [ ] Confirm **WhatsApp Business** (`com.whatsapp.w4b`) is shown as installed with its version number.
  - [ ] Confirm **Personal WhatsApp** (`com.whatsapp`) is shown as installed with its version number.
  - [ ] Enable **Accessibility service**:
    - On Android 13+ sideloaded APK: tap **App info** → tap **⋮** (top-right) → **Allow restricted settings** → return and turn on **GearGrid Phone** under Accessibility.
    - Confirm the tick turns green (`accessibility_on: true`).
  - [ ] Confirm **Battery optimisation off** + Vivo **Background power consumption → Allow** + **Auto-start → Allow** + GearGrid locked in Recent Apps.
  - [ ] Configure **Screen lock**: None, or Smart Lock / Extend Unlock keeping the phone unlocked while on the charger.
  - [ ] *(Optional)* Enable **Stay awake while charging** in Developer options.
- [ ] In GearGrid Web → Device Console / Automations → Senders, confirm `reported_state.whatsapp` shows both apps, versions, `accessibility_on: true`, `paused: false`.

## 2. Daily Self-Test (through Personal WhatsApp)
- [ ] Set your second mobile number in **Automations → Settings → Self-test WhatsApp numbers** (`self_test.whatsapp_to`).
- [ ] Tap **Send test now** on the phone (or trigger test from Automations → Senders).
- [ ] Confirm **Personal WhatsApp** (`com.whatsapp`) opens, fills the message, presses **Send once**, confirms the outgoing bubble, and returns to the Home screen.
- [ ] Confirm the test message arrives on your second phone and the Queue row is `SENT`.

## 3. Sinhala Message through WhatsApp Business
- [ ] Queue a Sinhala reminder message to your second test number via WhatsApp Business (`com.whatsapp.w4b`).
- [ ] Confirm **WhatsApp Business** opens, verifies the Sinhala text matches, presses **Send once**, confirms the bubble, and returns Home.
- [ ] Confirm Sinhala text arrives intact on the second phone.

## 4. Screen Locked Test
- [ ] Lock the Vivo phone with a PIN/pattern.
- [ ] Trigger a test message; confirm the phone does **not** try to bypass the lock screen and reports `screen_locked` (message stays queued / falls back as configured).
- [ ] Unlock the phone; confirm sending resumes cleanly.

## 5. WhatsApp Force-Stopped & Network Off During Report
- [ ] Force-stop WhatsApp Business in Android App Info, then trigger a test message; confirm `wa.me` launches WhatsApp Business cleanly and sends.
- [ ] Turn Wi-Fi & mobile data OFF right after a message sends (or test offline outbox): confirm the report is queued in Room `outbox` and delivered once data returns.

## 6. Reboot Mid-Send ("Never Twice")
- [ ] Start a send and restart the Vivo phone mid-send.
- [ ] Confirm after reboot: if Send was not pressed, it reports `not_attempted`; if Send may have been pressed, it reports `unverified` (`UNKNOWN` in Queue) and **never sends twice**.

## 7. Pause & Resume
- [ ] Switch **Pause WhatsApp sending** ON in Settings → Messaging → WhatsApp.
- [ ] Trigger a test message; confirm WhatsApp does **not** open.
- [ ] Switch **Pause WhatsApp sending** OFF; confirm normal sending resumes.

---

## Results Summary
| Check | Pass / Fail | Notes |
| :--- | :--- | :--- |
| 1. Setup & Android 13+ restricted settings | | |
| 2. Self-test via Personal WhatsApp | | |
| 3. Sinhala message via WhatsApp Business | | |
| 4. Screen locked (`screen_locked`) | | |
| 5. Force-stop & offline report retry | | |
| 6. Reboot mid-send (no dupes) | | |
| 7. Pause & resume | | |
