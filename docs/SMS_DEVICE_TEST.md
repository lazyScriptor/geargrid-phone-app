# Vivo Phone — Manual SMS Sender Device Test Script

Complete this checklist on the real Vivo shop phone before enabling **Live** mode for customers.
Record the exact device details below so the owner and support team have a permanent record.

## Device Details (fill in during testing)
- **Phone model:** *(e.g. Vivo Y18 / Y28 — fill in)*
- **Android version:** *(e.g. Android 14)*
- **OS skin & version:** *(e.g. Funtouch OS 14 / OriginOS 4)*
- **SIM 1 (Primary messaging SIM):** *(carrier & last 4 digits)*
- **SIM 2 (Backup shop SIM):** *(carrier & last 4 digits)*
- **Test recipient phone (owner's second number):** *(never a real customer)*
- **APK build / GitHub run:** *(link or build date)*
- **Tested by / Date:**

---

## 1. Vivo Background Survival & Setup Checklist
- [ ] Install the debug/release APK over the existing GearGrid Phone app (verify pairing and cached data survive Room 4 → 5 upgrade).
- [ ] In GearGrid Web → Device Console, grant **`sms_sender`** capability to this phone.
- [ ] On the phone, open **Settings → Messaging → SMS**:
  - [ ] Read the English/Sinhala consent notice and grant **`SEND_SMS`** permission.
  - [ ] Confirm **both SIMs** appear with carrier name, slot number, Ready status, and GearGrid role (Primary / Backup).
  - [ ] Tap **Battery & Auto-start** and enable:
    - **Settings → Battery → Background power consumption management → GearGrid → Allow high background power usage**
    - **Auto-start / Background activity → Allow**
    - Lock GearGrid in the Recent Apps screen (swipe down / padlock icon).
  - [ ] Confirm **Notifications** are allowed (ongoing foreground notification channel enabled).
- [ ] In GearGrid Web → Device Console / Automations → Senders, confirm `reported_state` shows:
  - [ ] Device model, Android version, OS skin, battery %, charging state, SIM list with stable `subscription_id`s, `sms_permission: true`.

## 2. Test SMS from SIM 1 & SIM 2
- [ ] Enter the test recipient number in **Automations → Settings → Self-test SMS numbers**.
- [ ] Tap **Send test now** (or trigger from Automations → Senders → Test) for **SIM 1 (Primary)**:
  - [ ] Quiet ongoing notification *"GearGrid is sending shop messages"* appears briefly.
  - [ ] Test SMS arrives on the test recipient phone from SIM 1's number.
  - [ ] Queue row transitions `QUEUED → LEASED → SENT` (and `DELIVERED` if carrier supports delivery reports).
- [ ] Repeat for **SIM 2 (Backup)**:
  - [ ] Test SMS arrives from SIM 2's number.

## 3. Sinhala 3-Segment Message (UCS-2)
- [ ] Queue a Sinhala test message of **150+ characters** (3 UCS-2 segments, 67 chars/part) to the test phone.
- [ ] Confirm the entire Sinhala message arrives intact without garbled characters or missing parts.
- [ ] Confirm status is `SENT` only after all 3 parts complete.

## 4. Primary SIM Removed → Backup SIM Fallback
- [ ] Remove or disable SIM 1 (Primary) in Android SIM settings.
- [ ] Wait for heartbeat (or tap **Sync now**); confirm Web shows SIM 1 as not ready.
- [ ] Trigger a test reminder; confirm the server picks **SIM 2 (Backup)** and the SMS arrives from SIM 2.
- [ ] Re-enable SIM 1.

## 5. Crash / Reboot Mid-Send ("Never Twice")
- [ ] Queue a test message and immediately restart the Vivo phone while the send is starting.
- [ ] After reboot, wait 1–2 minutes for `BootRecoveryReceiver` / `OutboundPollWorker`.
- [ ] Confirm the message is **never sent twice**; if it had reached `attempting` before reboot, confirm it appears as **`UNKNOWN`** in Automations → Queue for staff review.

## 6. Airplane Mode & Vivo Battery Saver
- [ ] Turn **Airplane mode ON** on the Vivo phone.
- [ ] Trigger a test message; confirm the phone reports `radio_off` and does not crash.
- [ ] Turn Airplane mode OFF; verify sending resumes.
- [ ] Turn **Vivo Battery Saver ON** and lock the screen for 20 minutes; verify a queued test message still sends via FCM or the 15-minute WorkManager check.

## 7. Burst Limit (26 Messages in 30 Minutes)
- [ ] Queue 26 short test messages to the test recipient number within 30 minutes.
- [ ] Confirm the first **25** send cleanly with **no Android approval popup**.
- [ ] Confirm message #26 is held/reported `rate_limited` and a **limit warning alert** appears (no runaway loop).

## 8. Pause & Resume
- [ ] On the phone, open **Settings → Messaging → SMS** and switch **Pause SMS sending** ON.
- [ ] Queue a test message; confirm the phone does **not** send it.
- [ ] Switch **Pause SMS sending** OFF; confirm queued message sends cleanly.
- [ ] Repeat using the server kill switch (**Automations → Senders → Pause**).

---

## Results Summary
| Check | Pass / Fail | Notes |
| :--- | :--- | :--- |
| 1. Setup & Vivo switches | | |
| 2. SIM 1 & SIM 2 test SMS | | |
| 3. Sinhala 3-segment SMS | | |
| 4. Primary removed → Backup | | |
| 5. Reboot mid-send (no dupes) | | |
| 6. Airplane mode & Battery Saver | | |
| 7. 26 messages / 30 min burst limit | | |
| 8. Pause & resume | | |
