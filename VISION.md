# AUTONOMOUS CORE — MASTER VISION (HPSTS 6-TASK BLUEPRINT)
Target Repo: `888znq/selfpatch-apk` (Drive Mirror Code: `APK` -> `APK_VISION.md.txt`)
Updated: 2026-12-07T19:49:44.199Z

> AI WORKFLOW RULE: Always read this `VISION.md` together with `PROGRESS.md` and the current repository files (via the `repo-mirror-puller` skill for repo code `APK`) before implementing any request.

---
## Task 1 — CERBERUS (20/62 done)
- **Subtitle:** Security, Permissions, Disk Integrity & Setup Gateway (सुरक्षा द्वार)
- **Status:** In Progress (चालू)
- **Role:** सिस्टम का अनिवार्य मुख्य गेट और privilege gatekeeper (खास तौर पर Moto G85 5G / Android 15 Hello UI के लिए): APK इंस्टॉल होते ही एक ही सिंगल-पेज ऑनबोर्डिंग विज़ार्ड दिखाता है जो मोटो G85 पर संभव हर permission, special access, service binding और Developer Options/Shizuku सेटिंग को लाइव टिक (✓) और क्रॉस (✗) के साथ ट्रैक करता है—और तब तक नहीं हटता जब तक सारी permissions मिल न जाएं। इसमें एक ही बार में सभी permissions देने के लिए ऑटोमेटेड ADB कमांड्स का विकल्प है, साथ ही बिना कंप्यूटर के भी हर सेटिंग इनेबल करने के लिए विस्तृत ऑन-स्क्रीन मैन्युअल फॉलबैक गाइडेंस शामिल है ताकि कोई भी permission छूट न जाए।
- **Stack:** Moto G85 5G (XT2427-3): Android 14 launch -> Android 15 Hello UI (minSdk 34 / targetSdk 35), Snapdragon 6s Gen 3, 8/12 GB RAM, UFS 2.2 + microSD, optical under-display fingerprint, Nano-SIM + eSIM, BT 5.1, Wi-Fi 5, USB-C 2.0, NFC (region-dependent), UWB/heart-rate नहीं; FGS APIs, Accessibility/Notification APIs, Shizuku Binder, Android Keystore / StrongBox, Settings Intents, AppOps, RoleManager, USB/Wireless-ADB, POSIX lstat / SHA-256 / SQLite WAL Inode Indexer, Binary Security Manifest
- **Constraints:** सिर्फ़ Moto G85 (Android 15 Hello UI) पर केंद्रित: Android 15 की 6-घंटे FGS सीमा, BOOT_COMPLETED से mic FGS शुरू नहीं हो सकता, SYSTEM_ALERT_WINDOW पाबंदियाँ, Restricted Settings (sideload) और background scan battery quota का पूरा पालन।
- **Pipeline Role:** सभी ज़रूरी permissions चालू करवाता है, encrypted vault व स्टोरेज integrity की रक्षा करता है और Eaglehawk व Hephaestus के लिए privacy safe-zone लागू करता है।

### Phase 1.1 — Permission मैट्रिक्स और शुरुआती सेटअप
- [x] **t1-1** — ज़रूरी Android Permissions की पूरी लिस्ट (Matrix) बनाना `[Security]`
  - सभी सामान्य permissions (`AccessibilityService`, `UsageStatsManager`, `NotificationListenerService`, Mic, `SYSTEM_ALERT_WINDOW`, `MediaProjection`, Battery exemption) और high-level permissions (Shizuku / Root) की लिस्टिंग।
- [x] **t1-2** — शुरुआती Core Device Permissions सेटअप पूरा करना `[Setup]`
  - टेस्ट डिवाइस पर बेसिक permissions देकर शुरुआती प्रोटोटाइपिंग के लिए वेरिफाई करना।

### Phase 1.2 — Android 14–16+ नियम और Privilege Gateway
- [x] **t1-3** — Android 14/15/16 Foreground Service (FGS) डिक्लेरेशन `[Kotlin]`
  - `AndroidManifest.xml` में सही `foregroundServiceType` (`microphone`, `mediaProjection`, `specialUse`) जोड़ना और Android 15+ की 6-घंटे `dataSync`/`mediaProcessing` व `BOOT_COMPLETED` सीमाओं का ध्यान रखना; Moto G85 पर minSdk 34 और targetSdk 35 रखना, और reboot के बाद mic FGS सीधे boot receiver से नहीं बल्कि user-visible activity/overlay पथ से शुरू करना।
- [x] **t1-4** — तेज़ Onboarding और Permission Checklist Wizard बनाना `[Kotlin]`
  - एक आसान स्टेप-बाय-स्टेप सेटअप स्क्रीन जो यूज़र को सीधे सही Android Settings पेज पर ले जाए और हर permission मिलते ही लाइव चेक दिखाए।
- [x] **t1-5** — Shizuku / Root डिटेक्शन और Fallback सिस्टम जोड़ना `[Security]`
  - Shizuku Binder API या `su` मौजूद होने पर raw `/dev/input/event*` और पूरा `logcat` अनलॉक करना; न होने पर बिना क्रैश हुए standard Accessibility API पर चलना।
- [x] **t1-6** — Android 15+ SYSTEM_ALERT_WINDOW नियम लागू करना `[Security]`
  - Background से foreground service शुरू करते समय visible-overlay नियम और सही exemption पथ फॉलो करना ताकि `SecurityException` क्रैश न हो।

### Phase 1.3 — Cryptographic Vault और Runtime Watchdog
- [x] **t1-7** — Android Keystore / StrongBox Hardware Vault बनाना `[Security]`
  - लोकल लॉग्स, binary pattern डेटा और Task 5 की API keys को डिवाइस के TEE/StrongBox से जुड़ी AES-256-GCM कुंजियों से एन्क्रिप्ट करना; G85 पर StrongBox की गारंटी नहीं, इसलिए `hasSystemFeature(FEATURE_STRONGBOX_KEYSTORE)` से जांचना और न हो तो TEE-backed Keystore fallback; vault unlock के लिए `BiometricPrompt` (optical under-display fingerprint)।
- [x] **t1-8** — Permission Health और Auto-Recovery Watchdog बनाना `[Kotlin]`
  - समय-समय पर चेक करना कि फोन के OEM ने Accessibility, Notification या Battery exemption बंद तो नहीं कर दिया—अगर हो, तो तुरंत 1-टैप रिकवरी अलर्ट देना।
- [x] **t1-9** — Privacy Redaction और Safe-Zone ब्लैकलिस्ट फ़िल्टर `[Security]`
  - बैंकिंग ऐप्स, पासवर्ड मैनेजर और `FLAG_SECURE` स्क्रीन की ब्लैकलिस्ट बनाना ताकि उन पर Eaglehawk तुरंत विज़ुअल/टेक्स्ट कैप्चर रोक दे।

### Phase 1.4 — Gate Engine और Privilege Ladder (Hardware-Agnostic)
- [x] **t1-registry** — Data-Driven Gate Registry और Ledger बनाना `[Architecture]`
  - हर gate एक table-row: permission/intent, minSdk-maxSdk, feature flag, OEM override, verify-function, fallback। Task 0 Hardware Profiler (`SDK_INT`, OEM, `hasSystemFeature`) से सिर्फ़ लागू gates चुनना; baseline: `MANUFACTURER=motorola`, model Moto G85 5G (XT2427-3), `SDK_INT` 34 या 35, मेल न खाए तो Ledger में warning; NFC और StrongBox runtime probe से तय करना; Ledger state: granted / denied / blocked / needs-ADB।
- [ ] **t1-ladder** — Privilege Ladder (Standard -> USB/Wireless-ADB -> Shizuku) `[Architecture]`
  - हर gate के लिए उपलब्ध सबसे सस्ता रास्ता अपने-आप चुनना: Moto G85 पर Windows PC से USB ADB एक-बार grants और Wi-Fi पर Wireless-ADB/Shizuku।
- [ ] **t1-lock** — Launch Lock: Mandatory Gates हरे होने तक मुख्य UI बंद `[Setup]`
  - पहली बार खुलते ही full-screen Gate Wizard; हर gate पर क्यों चाहिए का rationale, Mandatory बनाम Recommended टैग, reboot/process-death के बाद Ledger दोबारा verify और अधूरे gate से resume।
- [x] **t1-restricted** — Restricted Settings Unlock (Sideload APK, Android 13+) `[Security]`
  - Accessibility/Notification Listener/Device Admin toggle grey हों तो App Info -> ⋮ -> Allow restricted settings तक guide; ADB/Shizuku से `appops set <pkg> ACCESS_RESTRICTED_SETTINGS allow`; Moto G85 पर Android 15 होने से Advanced Protection (Android 16) लागू नहीं, सिर्फ़ `SDK_INT >= 36` पर check करना; Hello UI में App Info -> ⋮ का रास्ता पहले verify करना।

### Phase 1.5 — Runtime (Dangerous) Permission Gates
- [ ] **t1-rt-cam** — Camera Gate `[Security]`
  - `CAMERA` + FGS type `camera` (`FOREGROUND_SERVICE_CAMERA`); Android 12+ camera privacy toggle से block होने की स्थिति detect करके सीधे सही Settings पर ले जाना; G85 पर toggle है या नहीं `SensorPrivacyManager.supportsSensorToggle()` से जांचना।
- [ ] **t1-rt-mic** — Microphone Gate `[Security]`
  - `RECORD_AUDIO` + FGS type `microphone` (`FOREGROUND_SERVICE_MICROPHONE`); background capture के लिए FGS ज़रूरी, mic privacy toggle detect, और FGS शुरू करने से पहले `RECORD_AUDIO` granted होना ज़रूरी (Android 14+)।
- [ ] **t1-rt-loc** — Location Gate (Coarse -> Fine -> Background) `[Security]`
  - `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` पहले; `ACCESS_BACKGROUND_LOCATION` अलग दूसरे step में (Android 11+ पर Settings से Allow all the time); साथ में `ACCESS_MEDIA_LOCATION` और FGS type `location`।
- [ ] **t1-rt-pim** — Contacts, Accounts और Calendar Gate `[Security]`
  - `READ_CONTACTS`, `WRITE_CONTACTS`, `GET_ACCOUNTS`, `READ_CALENDAR`, `WRITE_CALENDAR` — नाम से call/message और meetings/reminders पढ़ने-बनाने के लिए।
- [ ] **t1-rt-phone** — Phone और Call Log Gate (पूरा Group) `[Security]`
  - `READ_PHONE_STATE`, `READ_PHONE_NUMBERS`, `CALL_PHONE`, `ANSWER_PHONE_CALLS`, `READ_CALL_LOG`, `WRITE_CALL_LOG`, `ADD_VOICEMAIL`, `USE_SIP`, `ACCEPT_HANDOVER` — एक ही step में माँगना; G85 में Nano-SIM + eSIM है, इसलिए `SubscriptionManager` से दोनों lines पढ़ना।
- [ ] **t1-rt-sms** — SMS और MMS Gate `[Security]`
  - `SEND_SMS`, `RECEIVE_SMS`, `READ_SMS`, `RECEIVE_WAP_PUSH`, `RECEIVE_MMS` (sideload/ROM में allowed, Play Store में restricted); पूरा नियंत्रण चाहिए तो Default SMS role अलग gate में।
- [ ] **t1-rt-media** — Media और Storage Gate (SDK के हिसाब से) `[Security]`
  - Android 13+: `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`; Android 14+: `READ_MEDIA_VISUAL_USER_SELECTED` मिले तो Allow all तक ले जाना; G85 पर minSdk 34 होने से पुराने `READ_EXTERNAL_STORAGE` branch की ज़रूरत नहीं; microSDXC कार्ड के लिए SAF या All Files Access (sp-files) इस्तेमाल करना।
- [ ] **t1-rt-body** — Activity और Motion Sensors Gate (Body Sensors नहीं) `[Security]`
  - `ACTIVITY_RECOGNITION` और `HIGH_SAMPLING_RATE_SENSORS`; Moto G85 में सिर्फ़ accelerometer, gyro, proximity और compass हैं, heart-rate सेंसर नहीं, इसलिए `BODY_SENSORS` और Health Connect flow छोड़ना।
- [ ] **t1-rt-nearby** — Nearby Devices Gate (BT 5.1 / Wi-Fi 5, UWB नहीं) `[Security]`
  - `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`, `NEARBY_WIFI_DEVICES`; G85 में UWB नहीं है इसलिए `UWB_RANGING` छोड़ना, और minSdk 34 होने से location-आधारित scan fallback की ज़रूरत नहीं।
- [ ] **t1-rt-notif** — Notification और Full-Screen Intent Gate `[Security]`
  - `POST_NOTIFICATIONS` (Android 13+), FGS channel का importance जांचना, और `USE_FULL_SCREEN_INTENT` (Android 14+ में special access, `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT`) अलग step में।
- [ ] **t1-rt-denied** — Permanently-Denied Recovery और Auto-Reset से बचाव `[Security]`
  - दो बार deny / Dont ask again होने पर सीधे App Info -> Permissions deep-link; unused-app auto-reset बंद करने के लिए `ACTION_AUTO_REVOKE_PERMISSIONS` ताकि दी हुई permissions चुपचाप वापस न हों।

### Phase 1.6 — Special App Access Gates (Settings Toggle)
- [ ] **t1-sp-overlay** — Display Over Other Apps `[Security]`
  - `SYSTEM_ALERT_WINDOW`: `ACTION_MANAGE_OVERLAY_PERMISSION` खोलना, `Settings.canDrawOverlays()` से verify; floating assistant bubble और Condylostylus overlays के लिए।
- [ ] **t1-sp-write** — Modify System Settings `[Security]`
  - `WRITE_SETTINGS`: `ACTION_MANAGE_WRITE_SETTINGS` -> `Settings.System.canWrite()`; brightness, ringtone और screen-timeout जैसी settings बदलने के लिए।
- [ ] **t1-sp-files** — All Files Access `[Security]`
  - `MANAGE_EXTERNAL_STORAGE`: `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` -> `Environment.isExternalStorageManager()`; Odonata full-disk scanner के लिए अनिवार्य।
- [ ] **t1-sp-install** — Install Unknown Apps और Package Visibility `[Security]`
  - `REQUEST_INSTALL_PACKAGES` (`ACTION_MANAGE_UNKNOWN_APP_SOURCES`), `REQUEST_DELETE_PACKAGES`, `QUERY_ALL_PACKAGES` — self-update और सभी installed apps दिखने के लिए।
- [ ] **t1-sp-usage** — Usage Access `[Security]`
  - `PACKAGE_USAGE_STATS`: `ACTION_USAGE_ACCESS_SETTINGS` -> `AppOpsManager` से verify; foreground app और usage events के लिए।
- [ ] **t1-sp-alarm** — Exact Alarms और Boot/Wake Permissions `[OS/Power]`
  - `SCHEDULE_EXACT_ALARM` (`ACTION_REQUEST_SCHEDULE_EXACT_ALARM`, `canScheduleExactAlarms()`), `USE_EXACT_ALARM`, `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED`, `RUN_USER_INITIATED_JOBS`।
- [ ] **t1-sp-dnd** — Do Not Disturb Access `[Security]`
  - `ACCESS_NOTIFICATION_POLICY`: `ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` -> `isNotificationPolicyAccessGranted()`; DND/Interruption filter पर नियंत्रण।
- [ ] **t1-sp-battery** — Battery Unrestricted और Doze Exemption `[OS/Power]`
  - `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, App battery usage को Unrestricted करना, `isIgnoringBatteryOptimizations()` से verify; Doze/App-Standby से बचाव; Moto G85 पर Settings -> Apps -> App -> Battery usage -> Unrestricted का रास्ता verify करना और 5000 mAh पर 24x7 mic FGS की बैटरी खपत मापना।
- [ ] **t1-sp-vpn** — VPN Consent (Local Network-Metadata Sensing) `[Security]`
  - `VpnService.prepare()` consent और `BIND_VPN_SERVICE`; Eaglehawk के network-metadata collector के लिए on-device local VPN, बिना किसी remote server के।
- [ ] **t1-sp-normal** — Install-Time Normal Permissions का पूरा Manifest `[Setup]`
  - `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE`, `NFC`, `VIBRATE`, `KILL_BACKGROUND_PROCESSES`, `EXPAND_STATUS_BAR`, `DISABLE_KEYGUARD`, `MODIFY_AUDIO_SETTINGS`, `USE_BIOMETRIC` और सभी `FOREGROUND_SERVICE_*` types declare करना; NFC के साथ `uses-feature nfc required=false` रखना क्योंकि G85 में NFC region-dependent है।

### Phase 1.7 — Service-Binding और Default-Role Gates
- [ ] **t1-bd-a11y** — Accessibility Service Gate (Full Capabilities) `[Kotlin]`
  - `BIND_ACCESSIBILITY_SERVICE` enable करवाना; config में `canRetrieveWindowContent`, `canPerformGestures`, `canTakeScreenshot`, key-event filtering माँगना; `enabled_accessibility_services` से live verify।
- [ ] **t1-bd-listener** — Notification Listener Gate `[Kotlin]`
  - `BIND_NOTIFICATION_LISTENER_SERVICE`: `ACTION_NOTIFICATION_LISTENER_SETTINGS` से enable, enabled-listeners से verify, और disconnect होने पर `requestRebind()` watchdog।
- [ ] **t1-bd-admin** — Device Admin Gate `[Security]`
  - `BIND_DEVICE_ADMIN`: `ACTION_ADD_DEVICE_ADMIN` से activate; `lockNow()` जैसी policies और uninstall-protection के लिए; पूरा Device Owner रास्ता Phase 1.8 में।
- [ ] **t1-bd-projection** — MediaProjection Consent और FGS Order `[Kotlin]`
  - `createScreenCaptureIntent()` consent (Android 14+ में हर session और single-app/full-screen चुनाव), FGS type `mediaProjection` पहले शुरू करना, token expire पर सुरक्षित re-prompt।
- [ ] **t1-bd-assistant** — Default Digital Assistant Role `[Setup]`
  - `RoleManager.ROLE_ASSISTANT` request या `ACTION_VOICE_INPUT_SETTINGS`; `VoiceInteractionService` + `BIND_VOICE_INTERACTION` declare; यही Hephaestus को OS-स्तर का default assistant बनाता है।
- [ ] **t1-bd-roles** — अन्य Default Roles (Home, Dialer, SMS, Browser, Notes) `[Setup]`
  - `ROLE_HOME`, `ROLE_DIALER`, `ROLE_SMS`, `ROLE_BROWSER`, `ROLE_CALL_SCREENING`, `ROLE_NOTES` के request intents; call/SMS पर असली नियंत्रण इन्हीं roles से मिलता है।
- [ ] **t1-bd-ime** — Input Method (Keyboard) Gate `[Kotlin]`
  - `BIND_INPUT_METHOD`: IME enable + `showInputMethodPicker()` से default चुनवाना; typed-text capture/inject के लिए, password fields का सम्मान करते हुए।

### Phase 1.8 — Developer Options, ADB और Shizuku Gates
- [ ] **t1-dv-unlock** — Developer Options Unlock Guide `[Setup]`
  - Build number 7 बार tap (`ACTION_DEVICE_INFO_SETTINGS`) -> `ACTION_APPLICATION_DEVELOPMENT_SETTINGS`; `DEVELOPMENT_SETTINGS_ENABLED` से verify; Moto G85 पर Settings -> About phone में Build number 7 बार tap।
- [ ] **t1-dv-wadb** — USB और Wireless Debugging Pairing (बिना PC) `[Setup]`
  - Android 11+ Wireless debugging की pairing code से on-device ADB client जोड़ना ताकि PC के बिना shell-level grants मिलें; Wi-Fi बदलने पर re-pair और adb authorization timeout बंद करने का guide; G85 का USB-C 2.0 ADB के लिए काफ़ी है, इसलिए Windows PC से एक-बार USB ADB grants सबसे सस्ता रास्ता है और Wireless debugging (Wi-Fi 5 चाहिए) बिना-PC fallback।
- [ ] **t1-dv-grants** — ADB Self-Grant Script (pm grant और appops) `[Security]`
  - `pm grant com.selfpatch.app` से `WRITE_SECURE_SETTINGS`, `READ_LOGS`, `DUMP`; `appops set` से `SYSTEM_ALERT_WINDOW`, `GET_USAGE_STATS`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`; `dumpsys deviceidle whitelist +com.selfpatch.app`।
- [ ] **t1-dv-secure** — WRITE_SECURE_SETTINGS से Auto-Enable (Manual Toggles ख़त्म) `[Security]`
  - Permission मिलते ही `Settings.Secure` में `enabled_accessibility_services`, `enabled_notification_listeners`, `voice_interaction_service`, `assistant` और default IME खुद सेट करना।
- [ ] **t1-dv-shizuku** — Shizuku Permission Flow और Auto-Restart `[Security]`
  - `moe.shizuku.manager.permission.API_V23` request, Wireless debugging से Shizuku start, reboot के बाद auto-restart (non-root पर reboot के बाद दोबारा start और Wi-Fi चाहिए, Ledger में needs-restart state रखना); granted होते ही ऊपर के सारे shell grants silently चलाना।
- [ ] **t1-dv-hidden** — Hidden API और Dev-Only Settings `[Security]`
  - `settings put global hidden_api_policy 1` (ADB) से hidden APIs; Dev Options में Stay awake, Disable adb authorization timeout; Moto पर Xiaomi/Samsung वाले extra toggles (permission monitoring, Auto Blocker) नहीं हैं।

### Phase 1.9 — Motorola Background-Survival Gates (Moto G85)
- [ ] **t1-oem-detect** — OEM Detect और Settings Deep-Link Table `[Architecture]`
  - `Build.MANUFACTURER/BRAND` से Motorola (`motorola`, model Moto G85 / XT2427-3, Hello UI) पहचानना; Motorola का intent + App Info fallback बनाना।
- [ ] **t1-oem-autostart** — Motorola Battery, Pop-up और Recents Gates `[OS/Power]`
  - Hello UI में Xiaomi जैसा अलग Autostart toggle आमतौर पर नहीं होता, पहले G85 पर जांचना; न हो तो Battery usage Unrestricted (sp-battery), Display over other apps (sp-overlay) और Adaptive Battery की जांच; recents में lock option हो तो इस्तेमाल करना।
- [ ] **t1-oem-lock** — Lock-Screen और Always-On Visibility Gates `[OS/Power]`
  - Show on lock screen, `setShowWhenLocked`, `USE_FULL_SCREEN_INTENT`, और Moto Secure / Hello UI की किसी भी battery-cleaner सेटिंग की जांच ताकि assistant lock-screen पर भी हमेशा पहुँच में रहे।

### Phase 1.10 — Final Audit, Re-Gate और Kill-Switch
- [ ] **t1-au-scan** — Full Gate Audit और Cerberus Score `[Benchmark]`
  - हर gate का live scan (`checkSelfPermission`, `canDrawOverlays`, AppOps check, role-holder check) और dashboard पर X/Y green score; जो red है उसका सीधा fix-button।
- [ ] **t1-au-watch** — Revoke/Change Detection और Auto Re-Gate `[Kotlin]`
  - `AppOpsManager.OnOpChangedListener` और periodic audit से permission बदलते ही alert; t1-8 Watchdog से जोड़कर वही gate दोबारा खोलना।
- [ ] **t1-au-kill** — Transparency Log और Kill-Switch `[Security]`
  - हर high-power gate पर user-visible indicator, Vault (t1-7) में encrypted audit log, और एक-टैप Revoke All / Safe Mode ताकि पूरा नियंत्रण हमेशा आपके हाथ में रहे।

### Phase 1.11 — Full-Disk Scanner, Inode Indexing और Threat/Leak Audit
- [x] **t2-1** — Full-Disk Integrity और Cross-Device Security मिशन तय करना `[Architecture]`
  - Cerberus के अंदर full-disk scanner और cross-device integrity monitor जोड़ना जो पूरे स्टोरेज की रक्षा करे।
- [x] **t2-2** — Storage Access Layer और POSIX lstat Walker (OdonataStorageScanner) `[Kotlin]`
  - Android `MANAGE_EXTERNAL_STORAGE` (`All Files Access`) और multi-threaded `Os.lstat` POSIX फाइल स्कैनिंग से symlinks व Safe-Zone को बचाते हुए पूरा स्टोरेज स्कैन करना।
- [x] **t2-3** — Incremental Inode और Mtime चेंज डिटेक्टर (OdonataInodeIndex) `[Storage]`
  - फाइल पाथ, साइज, inode, device और modified time का SQLite WAL इंडेक्स रखना ताकि अगली बार सिर्फ बदली हुई या नई फाइलें ही हैश हों।
- [x] **t2-4** — Streaming SHA-256 और Shannon Entropy Hasher (OdonataHasher) `[Security]`
  - ARMv8 crypto extensions (JCA SHA-256) और single-pass 256-bin Shannon entropy से फाइलों का तेज़ हैश व एन्ट्रॉपी निकालना।
- [x] **t2-5** — File Entropy और संदिग्ध Binary/APK एनालाइज़र (OdonataThreatAuditor) `[Security]`
  - छुपे/obfuscated high-entropy पेलोड, sideloaded APKs (manifest/dex/so जांच), और hidden ELF/executable dotfiles को पकड़ना।
- [x] **t2-6** — Sensitive Credential और Config लीक स्कैनर (OdonataThreatAuditor) `[Security]`
  - लोकल फोल्डर्स में गलती से खुले पड़े plaintext API keys, GitHub PATs, cloud secrets और private keys को ढूंढकर अलर्ट देना।
- [x] **t2-7** — Battery-Aware Background स्कैन शेड्यूलर (OdonataScanScheduler) `[OS/Power]`
  - Single-flight executor और battery threshold (< 20% पर defer) के साथ सुरक्षित background disk scan चलाना।

### Phase 1.12 — Compact Binary Security Manifest और Cross-Device Sync
- [x] **t2-8** — Compact Binary Security Manifest (`ODN1`) और HMAC Signing `[Binary IPC]`
  - डिवाइस के integrity snapshots (root hash, Cerberus gate score, findings) को compact `ODN1` binary payload में पैक कर `CerberusVault` HMAC-SHA256 से साइन करना।
- [x] **t2-9** — Cross-Device Manifest Sync और Live Security Dashboard UI `[Security]`
  - Firebase RTDB पर signed manifest sync कर peer devices से तुलना करना और `index.html` के shield dashboard से लाइव स्कैन चलाना।

---
## Task 2 — CONDYLOSTYLUS (7/8 done)
- **Subtitle:** Command Execution Engine (कमांड चलाने वाला हाथ)
- **Status:** Planned (आगे)
- **Role:** अत्यंत कम लेटेंसी (लक्ष्य ~5 ms) वाला विशुद्ध रूप से logic-less actuator: इसे कोई फ़र्क नहीं पड़ता कि काम सही है या ग़लत, payment या delete से जुड़ा है या किसी संवेदनशील चीज़ से—जैसे ही कोई कमांड मिले, बिना किसी सुरक्षा जांच, रोक या कन्फ़र्मेशन प्रॉम्प्ट के उसे तुरंत एग्ज़ीक्यूट करना ही इसका मुख्य काम है।
- **Stack:** FlatBuffers Action Opcodes, AccessibilityService Gestures, Android Intents, Shizuku/Shell Executor
- **Constraints:** पूरी तरह logic-less और zero-hesitation (~5 ms): कोई सुरक्षा रोक, नैतिक/सही-ग़लत फ़ैसला या payment/delete कन्फ़र्मेशन प्रॉम्प्ट नहीं; हर एक्शन के बाद स्क्रीन/स्टेट वेरिफ़ाई करके परिणाम वापस भेजना।
- **Pipeline Role:** Hephaestus (जो पहले Eaglehawk से लाइव कॉन्टेक्स्ट लेता है) से मिले binary action कमांड्स को तुरंत एग्ज़ीक्यूट करता है और सफल/असफल/undo सिग्नल वापस Eaglehawk के लर्निंग स्ट्रीम में भेजता है।

### Phase 3.1 — Execution मॉडल की रूपरेखा
- [x] **t3-1** — Condylostylus Actuator का रोल और पाइपलाइन कॉन्ट्रैक्ट `[Architecture]`
  - Condylostylus को dedicated execution engine के रूप में तय करना जो Eaglehawk के संदर्भ पर Hephaestus से मिले कमांड चलाए।

### Phase 3.2 — Command Protocol और Priority Queue
- [x] **t3-2** — Binary Action Opcode Schema बनाना (FlatBuffers) `[Binary IPC]`
  - छोटे और सटीक कमांड पैकेट डिज़ाइन करना: `ActionID`, `TargetPackage`, `NodeSelector` (ID/text/bounds), `GesturePath`, `TimeoutMs`, और `RollbackFlag`।
- [x] **t3-3** — Atomic Priority Execution Queue बनाना `[Kotlin]`
  - Thread-safe dispatcher बनाना जो एक के बाद एक macros, बिना टकराव वाले parallel काम, तुरंत cancellation और retry को संभाले।

### Phase 3.3 — Multi-Layer Android Actuators
- [x] **t3-4** — Accessibility UI Actuator बनाना (टच, टाइप, स्वाइप) `[Kotlin]`
  - बटन क्लिक, long-press, टेक्स्ट डालना (`ACTION_SET_TEXT`), स्क्रॉल, Home/Back/Recents और स्मूथ `GestureDescription` Bezier स्वाइप चलाना।
- [x] **t3-5** — Intent, Deep-Link और System API Actuator `[Kotlin]`
  - बिना स्क्रीन खोले सीधे सिस्टम एक्शन चलाना—ऐप स्क्रीन लॉन्च, Wi-Fi/Bluetooth/DND टॉगल, अलार्म, क्लिपबोर्ड और मीडिया कंट्रोल।
- [x] **t3-6** — ऑप्शनल Shizuku / Shell Privileged Executor `[Security]`
  - जब Cerberus पुष्टि करे कि Shizuku/Root उपलब्ध है, तो तेज़ `input tap/swipe`, `pm`, `am`, और `settings put` कमांड चलाना।

### Phase 3.4 — Verification, Safety और Feedback Loop
- [x] **t3-7** — Post-Action State Verifier बनाना `[Kotlin]`
  - हर एक्शन के बाद स्क्रीन/view hierarchy जांचना कि सही बदलाव हुआ या नहीं—तभी मल्टी-स्टेप macro का अगला कदम बढ़ाना।
- [ ] **t3-8** — Safety Guardrails और Undo/Rollback Hooks `[Security]`
  - पेमेंट, डिलीट या मैसेज भेजने जैसे बड़े कामों पर यूज़र से पक्की अनुमति लेना, और हर सफलता/असफलता/undo सिग्नल को वापस Eaglehawk के लर्निंग स्ट्रीम में भेजना।

---
## Task 3 — EAGLEHAWK (7/25 done)
- **Subtitle:** Autonomous Sensory Core & Local Pattern Engine (सेंसरी नर्वस सिस्टम)
- **Status:** Active Focus (मुख्य फोकस)
- **Role:** लगातार चलने वाला बैकग्राउंड सेंसरी सिस्टम जो टच, आवाज़, स्क्रीन, लॉग्स, सेंसर्स और नेटवर्क को पकड़कर एक ही तेज़ binary भाषा में बदलता है, बिना pre-trained bloat के यूज़र की आदतें खुद सीखता है और Hephaestus को लाइव कॉन्टेक्स्ट देता है।
- **Stack:** Lock-Free Ring Buffer (mmap/DirectByteBuffer), FlatBuffers Universal Schema, Scratch C++ Pattern Engine, ARM NEON / LiteRT
- **Constraints:** Zero-allocation डेटा कैप्चर; सिर्फ event-driven collectors; कोई भारी pre-trained model नहीं; < 5 ms में trigger scoring।
- **Pipeline Role:** 4-स्टेज कोर: Stream Interception -> Unified Binary Protocol -> Local Pattern Engine -> Hephaestus को Self-Patching लाइव स्ट्रीम।

### Phase 4.0 — Architecture डिज़ाइन और बड़े फैसले (अभी का चरण)
- [x] **t4-1** — सभी Multi-Modal Sensory इनपुट स्रोत तय करना `[Architecture]`
  - पूरा सेंसरी दायरा तय: UI/Touch, आवाज़/Audio, स्क्रीन विज़ुअल्स, System & App Logs, सेंसर्स (Accel/Gyro/Proximity/GPS) और नेटवर्क स्टेट/ट्रैफ़िक मेटाडेटा।
- [x] **t4-2** — Unified Memory Pool डिज़ाइन (Lock-Free Ring Buffer) `[Memory]`
  - Apple Unified Memory जैसा एक ही pre-allocated shared ring buffer (`ByteBuffer.allocateDirect` / C++ `mmap`), फिक्स हेडर (`[EventType: 1B][Timestamp: 8B][PayloadLen: 2B]`) के साथ—zero-copy और zero-GC।
- [x] **t4-3** — Universal Intermediate Binary Language रणनीति `[Binary IPC]`
  - धीमे Text/JSON की जगह फिक्स-लेंथ binary packets + FlatBuffers zero-copy चुनना, ताकि सभी सेंसर एक ही मशीनी भाषा में बोलें जिसे Hephaestus सीधे पढ़ सके।
- [x] **t4-4** — Zero-Pretrained-Model Scratch Learning सिद्धांत `[Architecture]`
  - भारी pre-trained AI मॉडल के बिना, यूज़र के खुद के लगातार चलने वाले binary स्ट्रीम से ही छोटा और सटीक लोकल पैटर्न मॉडल तैयार करना।
- [x] **t4-5** — Phase 1 Android Collector रणनीति और OS सीमाएं लिखना `[Architecture]`
  - सही नेटिव APIs (`AccessibilityService`, `UsageStatsManager`, `NotificationListenerService`, VAD `AudioRecord`, FIFO `SensorManager`, on-demand `MediaProjection`) और Android 14+ FGS नियम मैप करना।
- [ ] **t4-6** — फैसला #1: Standard Non-Root vs Shizuku/Root Hooks `[Decision]`
  - यह लॉक करना कि Phase 1 पहले सिर्फ standard Accessibility + FGS APIs पर बनेगा या शुरुआत से ही raw `/dev/input/event*` और full `logcat` के लिए dual-mode hooks जुड़ेंगे।
- [ ] **t4-7** — फैसला #2: Pure Kotlin ByteBuffer vs C++ NDK mmap Ring Buffer `[Decision]`
  - Lock-Free Ring Buffer के लिए शुरुआती भाषा चुनना—तेज़ प्रोटोटाइपिंग के लिए Kotlin या सीधे bare-metal स्पीड के लिए C++ NDK/JNI।

### Phase 4.1 — Stage 1: Stream Interception (सेंसरी लेयर)
- [x] **t4-8** — EaglehawkAccessibilityService हल्का कलेक्टर बनाना `[Kotlin]`
  - `TYPE_VIEW_CLICKED`, `TYPE_WINDOW_STATE_CHANGED`, और `TYPE_VIEW_TEXT_CHANGED` पकड़ना—पूरे UI ट्री को स्कैन किए बिना सिर्फ package name, view ID hash, text और bounds लेना।
- [x] **t4-9** — Event-Driven App, Notification और System State कलेक्टर `[Kotlin]`
  - `UsageStatsManager`, `NotificationListenerService`, और `BroadcastReceiver` (स्क्रीन ऑन/ऑफ, चार्जिंग, Wi-Fi/डेटा, हेडसेट) को सीधे ring buffer से जोड़ना।
- [ ] **t4-10** — VAD-Gated AudioRecord वॉइस स्ट्रीम कलेक्टर `[Native C++/NDK]`
  - Native कोड में हल्का RMS/zero-crossing Voice Activity Detector बनाना ताकि सिर्फ असली बातचीत होने पर ही raw PCM ऑडियो कैप्चर हो।
- [ ] **t4-11** — Hardware-Batched Sensor कलेक्टर (SensorManager) `[Kotlin]`
  - Accelerometer, Gyroscope और Proximity सेंसर्स को `maxReportLatencyUs` hardware FIFO batching के साथ जोड़ना ताकि बीच में मुख्य CPU सोता रहे।
- [ ] **t4-12** — On-Demand MediaProjection विज़ुअल स्नैपशॉट कलेक्टर `[Kotlin]`
  - सिर्फ ज़रूरत पड़ने पर (जैसे गेम या खाली canvas जहाँ Accessibility टेक्स्ट न दे) छोटे स्केल का फ्रेम कैप्चर करना और binary फीचर निकालकर raw bitmap तुरंत मिटाना।
- [ ] **t4-13** — Single/Multi-Producer Lock-Free Ring Buffer कोड करना `[Native C++/NDK]`
  - फिक्स 4–8 MB का pre-allocated circular buffer बनाना जिसमें atomic read/write cursors हों और लोड बढ़ने पर सबसे पुराना फ्रेम आराम से ओवरराइट हो जाए।

### Phase 4.2 — Stage 2: Unified Binary Protocol (कॉमन भाषा)
- [ ] **t4-14** — Universal Event Schema लिखना (eaglehawk_stream.fbs) `[Binary IPC]`
  - FlatBuffers schema बनाना जिसमें सभी इवेंट्स (`TouchEvent`, `AudioFrame`, `ScreenPatch`, `SensorBatch`, `SysLogEvent`, `ActionOutcome`) और छोटा binary हेडर तय हो।
- [ ] **t4-15** — flatc Zero-Copy Accessors कम्पाइल करना (Kotlin व C++) `[Binary IPC]`
  - Gradle/CMake बिल्ड में `flatc` जोड़ना ताकि पैकेट्स बिना deserialization खर्च के सीधे मेमोरी से पढ़े जा सकें।
- [ ] **t4-16** — Binary Symbol और Entity Interning डिक्शनरी `[Memory]`
  - बार-बार आने वाले शब्दों (package names, view IDs, UI states, audio clusters) को छोटे 16-bit/32-bit नंबर token IDs में बदलना ताकि स्टोरेज कम और स्पीड बहुत तेज़ हो।
- [ ] **t4-17** — Append-Only Binary Log Store और Compactor `[Storage]`
  - ताज़ा binary स्ट्रीम को डिस्क की memory-mapped ring फाइलों में सेव करना और पुराने कच्चे डेटा को अपने-आप निचोड़कर हल्के पैटर्न में बदलना।

### Phase 4.3 — Stage 3: Scratch-Built Local Pattern Engine
- [ ] **t4-18** — Temporal Sequence और Co-Occurrence Miner बनाना `[Native C++/NDK]`
  - खुद के हल्के डेटा स्ट्रक्चर (Prefix Tries, Variable-Order Markov Chains, Bloom/Count-Min Sketches) से ऐप्स, समय और सेंसर्स के बीच यूज़र की रोज़मर्रा की आदतें पकड़ना।
- [ ] **t4-19** — Compact Online Vector/Embedding Learner बनाना `[Native C++/NDK]`
  - छोटा scratch-built C++ matrix/embedding updater (online Hebbian / SGD / INT8 weights) जो एक जैसे multimodal कॉन्टेक्स्ट को intent vectors में ग्रुप करे।
- [ ] **t4-20** — Action-Reaction और Undo Reinforcement लूप `[Architecture]`
  - यूज़र के कन्फर्मेशन, सुधार और तुरंत "Undo/Back" दबाने को पॉजिटिव/नेगेटिव फीडबैक मानकर पैटर्न की सटीकता लगातार बढ़ाना।
- [ ] **t4-21** — Real-Time Predictive Trigger Evaluator बनाना `[Native C++/NDK]`
  - लाइव आने वाले binary tokens को सीखे हुए पैटर्न से < 5 ms में मैच करना ताकि सही समय पर Hephaestus को पहले से कॉन्टेक्स्ट अलर्ट मिल सके।

### Phase 4.4 — Stage 4: Self-Patching Pipeline और NPU स्पीड
- [ ] **t4-22** — Hot-Swappable Rule और Weight Patch सिस्टम `[Architecture]`
  - Eaglehawk की Foreground Service को बंद या रीस्टार्ट किए बिना ही लोकल पैटर्न इंजन की नई weight tables और decision graphs को तुरंत अपडेट करना।
- [ ] **t4-23** — ARM NEON SIMD और LiteRT CompiledModel ऑप्टिमाइज़ेशन `[Hardware/NPU]`
  - भारी vector/matrix कैलकुलेशन को C++ NEON intrinsics या LiteRT 2.x GPU/NPU delegates (NN HAL के ज़रिए, पुराने NNAPI के बिना) पर शिफ्ट करना।
- [ ] **t4-24** — Hephaestus (Task 4) से Zero-Copy IPC Bridge जोड़ना `[Binary IPC]`
  - एक shared-memory चैनल खोलना जिससे Hephaestus को Eaglehawk का लाइव binary कॉन्टेक्स्ट स्ट्रीम बिना किसी देरी के तुरंत मिले।
- [ ] **t4-25** — Tier-0 Fast-Path Custom Voice Spells (Binary On/Off State Controls) `[Hardware/NPU]`
  - बहुत कम शब्दों और सिर्फ़ दो-अवस्था (On/Off) वाले ज़रूरी फ़ोन कंट्रोल्स/सेटिंग्स (जैसे फ़्लैशलाइट या ब्लूटूथ ऑन/ऑफ़ और अन्य बाइनरी टॉगल) को तेज़ (< 40 ms) Tier-0 CNN फ़ास्ट-पाथ पर चलाने के लिए कस्टम वॉइस स्पेल रिकॉर्ड, सेव और लाइव टेस्ट करने की सुविधा जोड़ना—ताकि डिफ़ॉल्ट शब्दों के बजाय अपनी रिकॉर्ड की गई आवाज़/स्पेल (जैसे "BT on"/"BT off") से भी तुरंत एक्ज़ीक्यूशन और वेरिफ़िकेशन हो सके।

---
## Task 4 — HEPHAESTUS (5/11 done)
- **Subtitle:** Personalized Hybrid Voice Assistant & Reasoning Brain (दिमाग)
- **Status:** Planned (आगे)
- **Role:** हाइब्रिड रीज़निंग असिस्टेंट जो Gemini वॉयस मॉडल्स के साथ प्रशिक्षित होकर उच्च-स्तरीय समझ प्राप्त करता है। इसकी संरचना में Silero VAD, Whisper डिस्टिल्ड वर्शन, और एक स्थानीय SLM शामिल हैं जो इंटरनेट न होने पर भी निर्बाध, निजी और कम लेटेंसी वाली स्थानीय बातचीत सुनिश्चित करते हैं और Eaglehawk के सेंसरी डेटा के आधार पर Condylostylus से क्रियान्वयन करवाते हैं।
- **Stack:** Offline Wake-Word/Prosody, Tier-1 Local Intent (< 100ms), Tier-2 Frontier LLM APIs, FlatBuffers to Condylostylus
- **Constraints:** रोज़ के पर्सनल कमांड < 100 ms में ऑफलाइन चलने चाहिए; क्लाउड भेजने से पहले प्राइवेसी फ़िल्टर ज़रूरी; बोलते समय बीच में टोकने (barge-in) का तुरंत सपोर्ट।
- **Pipeline Role:** सबसे ऊपरी सोचने वाली लेयर जो पूरा चक्र बंद करती है: Eaglehawk कॉन्टेक्स्ट पढ़े -> सोचे -> Condylostylus को कमांड दे -> नतीजा वापस Eaglehawk में लॉग करे।

### Phase 5.1 — Conceptual Architecture और इंटीग्रेशन
- [x] **t5-1** — Hephaestus Hybrid और Tone-Aware मिशन तय करना `[Architecture]`
  - ऐसा पर्सनल वॉइस असिस्टेंट डिज़ाइन तय करना जो तेज़ लोकल प्रोसेसिंग + Frontier AI APIs को मिलाए और शब्दों के साथ आवाज़ का लहज़ा भी समझे।
- [x] **t5-2** — Eaglehawk -> Hephaestus -> Condylostylus क्लोज़्ड लूप `[Architecture]`
  - पूरा एंड-टू-एंड फ्लो लॉक करना जहाँ Hephaestus, Eaglehawk की binary भाषा पढ़कर Condylostylus को सटीक एक्शन कमांड भेजे।

### Phase 5.2 — Audio, Prosody और लहज़ा (Tone) पाइपलाइन
- [ ] **t5-3** — लो-पावर Wake-Word और Barge-In डिटेक्टर बनाना `[Native C++/NDK]`
  - हमेशा तैयार रहने वाला हल्का ऑफलाइन वेक-वर्ड ट्रिगर, जिसमें असिस्टेंट के बोलते समय आप बीच में ही टोककर नया कमांड दे सकें।
- [ ] **t5-4** — Local Speech-to-Text + Acoustic Prosody एक्सट्रैक्टर `[Hardware/NPU]`
  - सिर्फ शब्द ही नहीं बल्कि आवाज़ की पिच, स्पीड, ज़ोर और ठहराव पकड़ना ताकि इमोशनल टोन (जल्दी में, नाराज़, सामान्य, धीरे बोलना) समझ आ सके।

### Phase 5.3 — Hybrid Cognitive Router (Local तेज़ + Frontier API)
- [ ] **t5-5** — Eaglehawk Binary Context Decoder बनाना `[Binary IPC]`
  - Eaglehawk से आने वाले लाइव binary पैकेट्स (अभी खुला ऐप, हाल के एक्शन, पैटर्न, सेंसर स्टेट) को पढ़ना ताकि आपको हर बात दोहरानी न पड़े।
- [x] **t5-6** — Tier-1 Local Fast-Path Intent इंजन बनाना `[Hardware/NPU]`
  - बार-बार होने वाले पर्सनल कमांड, डिवाइस कंट्रोल और Eaglehawk के सीखे हुए रूटीन को बिना इंटरनेट < 100 ms में 100% ऑफलाइन चलाना।
- [x] **t5-7** — Tier-2 Frontier API Escalation Gateway बनाना `[Kotlin]`
  - मुश्किल या मल्टी-स्टेप सोच वाले सवालों को प्राइवेसी-फ़िल्टर किए हुए छोटे सारांश के साथ क्लाउड APIs (Gemini / Groq / Claude) पर भेजना और ऑफलाइन होने पर सही fallback देना।
- [x] **t5-8** — Personalized Long-Term Memory और Preference Graph `[Storage]`
  - एक लोकल मेमोरी बनाना जो धीरे-धीरे आपके बात करने के तरीके, छोटे/विस्तृत जवाब की पसंद, शॉर्टकट्स और खास शब्दों को याद रखे।

### Phase 5.4 — Action Orchestration और Voice आउटपुट
- [ ] **t5-9** — Condylostylus (Task 2) के लिए Structured Command Emitter `[Binary IPC]`
  - समझे गए इरादे (intent) को वेरिफाइड FlatBuffers एक्शन सीक्वेंस में बदलकर Condylostylus को भेजना, और संवेदनशील कामों पर यूज़र से पूछना।
- [ ] **t5-10** — Low-Latency Adaptive Text-to-Speech (TTS) `[Kotlin]`
  - यूज़र के मूड और माहौल के हिसाब से तुरंत बोलकर जवाब देना (व्यस्त होने पर छोटा/धीमा, और प्लानिंग करते समय विस्तार से)।
- [ ] **t5-11** — Continuous Learning Feedback Loop बंद करना `[Architecture]`
  - हर पूरे हुए कमांड और यूज़र की प्रतिक्रिया को वापस Eaglehawk के binary स्ट्रीम में सेव करना ताकि धीरे-धीरे क्लाउड वाले काम भी Tier-1 Local में शिफ्ट हो जाएं।
