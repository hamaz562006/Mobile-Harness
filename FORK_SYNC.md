# راهنمای همگام‌سازی خودکار فورک **1code harness** با ریپوی اصلی

این ساختار طوری طراحی شده که تمام تغییرات اختصاصی فورک از هسته ریپوی اصلی (`techjarves/Mobile-Harness`) **جدا** باشند تا هر زمان نسخه جدیدی منتشر شد، بتوانید با کمترین کانفلیکت سینک کنید.

## ۱. لایه‌های تفکیک تغییرات فورک

1. **فایل‌های اختصاصی فورک (محافظت‌شده با `.gitattributes`):**
   - `app/fork.gradle.kts` — تنظیمات بیلد فورک (`applicationId = com.hamaz.mobileharness`، `targetSdk = 36`، `versionCode/versionName`، `stableDebug`، بدون embed کردن فایل‌های `.tar.zst`).
   - `app/src/main/java/com/jarves/mh/router/**` — یکپارچه‌سازی 9Router.
   - `app/src/main/java/com/jarves/mh/model/ProviderCatalog.kt` و `FallbackPolicy.kt` — کاتالوگ پروایدرها و Free models.
   - `app/src/main/java/com/jarves/mh/runtime/FallbackChain.kt`، `FallbackUpstream.kt`، `SharedChangeControl.kt` و `LocalFormatGateway.kt`.
   - `app/src/main/java/com/jarves/mh/MhApp.kt`، `res/font/**`، `assets/fonts/**` و `res/values-fa/**` — زبان فارسی، RTL و فونت وزیرمتن.
   - `app/src/main/java/com/jarves/mh/ui/theme/Theme.kt` — تم و رنگ‌های Accent.
   - `app/src/main/res/xml/locales_config.xml`، `mobile-harness-update.json`، `PROGRESS.md` و `.github/workflows/**`.

2. **نقاط اتصال کوچک در فایل‌های مشترک (مشخص‌شده با `[FORK-START]` / `[FORK-END]`):**
   - `app/build.gradle.kts` (فقط دو بلوک: `appUpdateManifestUrl = ""` و `apply(from = "fork.gradle.kts")`)
   - `app/src/main/cpp/CMakeLists.txt` (مسیر cache برای `com.hamaz.mobileharness`)
   - `app/src/main/AndroidManifest.xml` (`<queries>`، `QUERY_ALL_PACKAGES`، `android:name=".MhApp"`)
   - `MainActivity.kt`، `ApiKeyVault.kt`، `AppPreferences.kt`، `Models.kt`، `ModelLabels.kt`، `AgentDriver.kt`، `RuntimeBridge.kt`، `RuntimeExecutionService.kt`، `ClaudeRuntimeBridge.kt`، `DshRuntimeBridge.kt`، `AntigravityRuntimeBridge.kt`، `ProviderApiClient.kt`، `AppLanguage.kt`.

## ۲. دستور سینک در آینده (یک دستور)

```bash
chmod +x scripts/sync-upstream.sh
./scripts/sync-upstream.sh
```

این اسکریپت:
1. درایور `merge=ours` را فعال می‌کند تا فایل‌های اختصاصی فورک هرگز بازنویسی نشوند.
2. آخرین تغییرات `techjarves/Mobile-Harness` را روی یک برنچ جدید (`sync/upstream-YYYYMMDD`) merge می‌کند.
3. زبان‌های حذف‌شده (`ar`, `es`, `hi`, `ru`, `zh`) را دوباره پاک می‌کند.
4. اسکریپت `scripts/verify-fork-hooks.py` را اجرا می‌کند تا سالم بودن تمام مارکرها، هوک‌ها و فایل‌های XML تأیید شود.

## ۳. گردش کار خودکار GitHub Actions

فایل `.github/workflows/sync-upstream.yml` به‌صورت هفتگی (و همچنین به‌صورت دستی از تب Actions) بررسی می‌کند که آیا کامیت جدیدی در ریپوی اصلی هست یا نه.

## ۴. پچ‌های آماده برای ۸ فایل بزرگ UI/Runtime

برای جلوگیری از ازدست‌رفتن هیچ‌یک از امکانات فورک (9Router، Free models، Fallbacks، Accent color، فارسی/RTL)، در این همگام‌سازی نسخهٔ سالم فورک برای ۸ فایل بسیار بزرگ حفظ شده و تفاوت‌های کامل نسخه **v1.0.11** ریپوی اصلی برای بررسی و تزریق مرحله‌ای در پوشه `docs/upstream-v1.0.11-patches/` قرار گرفته‌اند:
- `MainViewModel.kt`
- `PocketDevApp.kt`
- `AgentScreen.kt`
- `SettingsScreenModern.kt`
- `RuntimeInstaller.kt`
- `AndroidBuildSupport.kt`
- `AndroidAppInstaller.kt`
- `AndroidAppInstallReceiver.kt`
