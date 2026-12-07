# LIFE ERP — Android app (WebView wrapper)

Opens the LIFE mobile app page (`portal.lifescc.com/new-mobile-login--testing-kavya`) full-screen.
Every change saved on that portal page reaches the app instantly — rebuild only for native changes
(icon, name, permissions, bridge).

* Back button / swipe → handled by the page (`window.LIFE_APP_BACK`): popups close first, then in-app back; never leaves to other portal pages.
* Screen lock (fingerprint / face / PIN / pattern), relocks after 1 minute in background.
* Camera, microphone, location, file upload, downloads.
* `window.LifeApp` bridge: `dial(tel,id)` + `LIFE_CALL_DONE(json)`, `getCallLog(sinceMs)`, `shareImage(b64,text)`,
  `openExternal(url)`, `showNotice(title,body)`, `exitApp()`, `logout()`, `version()`.

Build: push to branch `life-erp` → GitHub Actions publishes
https://github.com/Narenreddy66/cc-lifeapp/releases/download/life-erp/LIFE-ERP-App.apk

Signing: set repo secrets `LIFE_KS_B64` (base64 keystore), `LIFE_KS_PASS`, `LIFE_KS_ALIAS` so every version installs over the
previous one. Without them the build is debug-signed. Bump `versionCode`/`versionName` in `app/build.gradle` per release.
