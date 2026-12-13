# Background screen (virtual display) — research, design, seema

Sawaal: kya agent phone par ek **alag floating chhoti screen** kholkar
usi ke andar app chala sakta hai, jabki user apni asal screen par
YouTube aaram se chalaye? Kuch app (Shizuku/Rikka parivaar ke aas-paas
ke project, jaise agent-vscreen, Mika, PocketScreen) aisa karte dikhte
hain. Ye note unki **chaal samajhkar** (code copy kiye bina) HarkPhone
ke liye raasta tay karta hai.

## Chhota jawab

**Bina root/Shizuku/wireless-debugging ke poora sambhav nahi hai.**
Android ka niyam hai: aam app jo virtual display banata hai wo
*untrusted/private* hota hai — us par sirf usi app ka content
(Presentation) dikh sakta hai, dusri app ki activity wahan host nahi
hoti. Dusri app ko alag display par chalane ke liye display ka
*trusted, task-hosting* hona lazmi hai, aur wo adhikaar sirf system /
shell (uid 2000) / root ke paas hai.

Isliye v0.3.0 me ye feature **nahi** ghusaya gaya — glow kinara,
floating button, raftaar aur UI pehle pakke kiye gaye. Neeche design
taiyaar hai taaki agle version me surakshit roop se bane.

## Android me asal sthiti

| Rasta | Kya hota hai | Seema |
|---|---|---|
| `DisplayManager.createVirtualDisplay` (aam app) | Apna virtual display banta hai, apni app ka content (Presentation) dikhta hai | Dusri app ki activity host nahi hoti; `ActivityOptions.setLaunchDisplayId` dene par bhi launch fail/ignore hota hai kyunki display trusted/task-hosting nahi hai |
| MediaProjection | Screen capture/mirror ke liye virtual display | Ye sirf tasveer lena hai, alag kaam-wali screen nahi. Har session user consent, Android 14+ par ek token ek hi baar |
| AccessibilityService | Dusre display ke window padh sakta hai (`AccessibilityWindowInfo.displayId`), tree mil sakta hai | `dispatchGesture` display-scoped pakka nahi hai — tap asal (default) display par ja sakta hai. Input alag display par bhejne ke liye shell chahiye |
| Freeform / multi-window | Kuch phone par app chhoti window me khulta hai | User ki screen phir bhi ghirti hai, har app support nahi karta, input usi display par rehta hai — asal hal nahi |
| **Shell (uid 2000) — Shizuku / wireless debugging** | Trusted virtual display, task hosting/system decorations, app launch, display-tagged input injection, screenshot surface | Yahi asal raasta hai. Root ki zaroorat nahi; wireless debugging (Android 11+) se shell milta hai |
| Root | Sab kuch | Zaroorat se zyada; salah nahi |

Rika/Shizuku wale app yahi karte hain: Shizuku ek process shell uid se
chalata hai (wireless debugging pairing se, bina computer ke Android
11+ par), aur app us process (UserService) ke zariye trusted virtual
display banakar dusri app wahan kholta hai, chhoti floating window me
preview dikhata hai. Mika jaisi chaal me wahi shell process wireless
debugging pairing se khud uthaya jata hai.

## HarkPhone ke liye design (agla version)

Siddhant: **optional mode, default band.** Maujooda rasta (asal screen
+ glow + floating Pause) waisa hi chalega; background screen sirf tab
jab user khud chalu kare aur Shizuku taiyaar ho.

1. **Shizuku jod** — Shizuku API library (chhoti hai) app me; manifest
   me provider + permission. Apna wireless-ADB pairing client likhna
   bhaari aur jokhim bhara hai (crypto/pairing protocol), isliye
   Shizuku behtar hai. App me "Background screen (Shizuku)" hissa:
   Shizuku hai ya nahi, chalu hai ya nahi, permission mili ya nahi —
   teeno haalat saaf dikhen, kadam ke saath.
2. **UserService (shell uid)** — AIDL se ye kaam:
   - `createDisplay(width, height, dpi)` → trusted virtual display,
     surface ImageReader ko (preview + screenshot ke liye), IME policy
     HIDE (keyboard asal screen par na khule).
   - `launch(package)` — `ActivityOptions.setLaunchDisplayId` +
     zaroorat par hidden activity-manager raasta.
   - `injectTap/Type/Scroll/Back` — `IInputManager` se display-tagged
     input; type ke liye pehle accessibility SET_TEXT (display ke tree
     se), phir input.
   - `release()` — kaam khatm/Pause par display band, app task saaf.
3. **Padhna** — Accessibility windows ko `displayId` se chhanto; sirf
   background display ka tree agent ko do. Guard (banking/password)
   wahan bhi waisa hi lagega.
4. **Floating preview** — accessibility overlay me chhoti window jo
   background screen ki taaza tasveer dikhaye (halki frame-dar, sirf
   kaam ke samay). Tap = Pause, lamba dabaye = takeover/stop ka
   vikalp. Neela glow preview ke kinare par (asal screen par nahi).
5. **Command routing** — `display: "background" | "main"` vikalp;
   default main, taaki purana vyavhaar na toote. Helper me
   `--background` jhanda.
6. **Halkaapan** — dusri screen render hone se battery zyada lagegi,
   isliye display sirf kaam ke samay bane, khaali baithe to band ho
   jaye; preview chhota aur kam frame-dar rakho.

## Abhijit/user ko kya karna padega (jab ye bane)

1. Shizuku app install karo.
2. Developer options me **Wireless debugging** ON karke Shizuku ko
   pairing code se start karo (Android 11+; computer nahi chahiye).
   Kuch phone par har reboot ke baad Shizuku dobara start karna padta
   hai; kuch par auto-start ho jata hai.
3. HarkPhone kholkar Shizuku permission do, "Background screen" ON karo.
4. Pehla test: agent background screen par koi app khole, user asal
   screen par YouTube chalaye — dono saath chalein to pakka.

## Jaanch pehle chhota spike (code se pehle)

User ke asal phone (model/Android version) par parkho: trusted display
banta hai ya nahi, ek aam app wahan khulta hai ya nahi, tap/type sahi
display par jata hai ya nahi, preview dikhta hai ya nahi, keyboard
asal screen par to nahi khulta, Pause par sab rukta hai ya nahi.
OEM (Xiaomi/Samsung/Oppo…) aur Android version ke hisaab se hidden API
ka vyavhaar badalta hai — ek phone par chalna sab par chalne ka saboot
nahi hai.

## Seemaen

- Kuch app virtual display par khulne se mana kar sakte hain; secure
  (banking/DRM) content wahan bhi guard se band rahega.
- Audio, notification, camera/mic wale kaam background display par
  ajeeb vyavhaar kar sakte hain.
- Shizuku band/reboot ho to background mode band — app saaf bata dega
  aur asal-screen wala rasta chalega.

## Srot (chaal samajhne ke liye, code copy nahi)

- agent-vscreen (Shizuku/root, floating preview): https://github.com/kilolonion/agent-vscreen
- PocketScreen (Shizuku UserService, hidden display): https://github.com/AlreadyNoob/pocketscreen
- Android DisplayManager: https://developer.android.com/reference/android/hardware/display/DisplayManager.html
- Android MediaProjection: https://developer.android.com/media/grow/media-projection
- Shizuku API: https://github.com/thedjchi/Shizuku-API
