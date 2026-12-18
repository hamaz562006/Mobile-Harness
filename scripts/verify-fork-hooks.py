#!/usr/bin/env python3
"""Verify that all 1code harness fork hooks and owned files remain intact after an upstream sync."""
import os, sys, xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
errors = []

REQUIRED_FILES = [
    "app/fork.gradle.kts",
    "app/src/main/java/com/jarves/mh/MhApp.kt",
    "app/src/main/java/com/jarves/mh/model/ProviderCatalog.kt",
    "app/src/main/java/com/jarves/mh/model/FallbackPolicy.kt",
    "app/src/main/java/com/jarves/mh/router/NineRouterManager.kt",
    "app/src/main/java/com/jarves/mh/runtime/SharedChangeControl.kt",
    "app/src/main/java/com/jarves/mh/runtime/FallbackChain.kt",
    "app/src/main/res/values-fa/strings.xml",
    "app/src/main/res/font/vazirmatn_regular.ttf",
    "app/src/main/assets/fonts/Vazirmatn-Regular.ttf",
    ".github/workflows/android-ci.yml",
]
for rel in REQUIRED_FILES:
    if not os.path.exists(os.path.join(ROOT, rel)):
        errors.append(f"Missing fork-owned file: {rel}")

# Ensure excluded upstream locales stayed deleted
for loc in ["values-ar", "values-es", "values-hi", "values-ru", "values-zh"]:
    p = os.path.join(ROOT, "app/src/main/res", loc)
    if os.path.exists(p):
        errors.append(f"Excluded upstream locale re-appeared: app/src/main/res/{loc}")

# Check key fork markers / values
CHECKS = [
    ("app/build.gradle.kts", 'apply(from = "fork.gradle.kts")'),
    ("app/fork.gradle.kts", 'applicationId = "com.hamaz.mobileharness"'),
    ("app/src/main/cpp/CMakeLists.txt", '/data/data/com.hamaz.mobileharness/cache/'),
    ("app/src/main/AndroidManifest.xml", 'android:name=".MhApp"'),
    ("app/src/main/java/com/jarves/mh/model/Models.kt", "FREE_MODELS"),
    ("app/src/main/java/com/jarves/mh/model/Models.kt", "NINE_ROUTER"),
    ("app/src/main/java/com/jarves/mh/ui/theme/AppLanguage.kt", 'FARSI("fa"'),
    ("app/src/main/java/com/jarves/mh/ui/theme/Theme.kt", "AccentColor"),
    ("app/src/main/java/com/jarves/mh/ui/theme/Theme.kt", "VazirmatnFamily"),
    ("app/src/main/java/com/jarves/mh/data/AppPreferences.kt", "accentColor"),
    ("app/src/main/java/com/jarves/mh/data/AppPreferences.kt", "taskProtectionEnabled"),
]
for rel, needle in CHECKS:
    p = os.path.join(ROOT, rel)
    if not os.path.exists(p):
        errors.append(f"Missing file for check: {rel}")
        continue
    with open(p, encoding="utf-8") as f:
        if needle not in f.read():
            errors.append(f"Missing fork hook `{needle}` in {rel}")

# Validate balanced [FORK-START:] / [FORK-END:] markers
for dirpath, _, files in os.walk(ROOT):
    if any(skip in dirpath for skip in ("upstream-v1.0.11-patches", ".git", "scripts")):
        continue
    for fn in files:
        if fn.endswith((".kt", ".xml", ".kts", ".txt")):
            p = os.path.join(dirpath, fn)
            with open(p, encoding="utf-8", errors="ignore") as f:
                txt = f.read()
            s, e = txt.count("[FORK-START:"), txt.count("[FORK-END:")
            if s != e:
                errors.append(f"Unbalanced fork markers in {os.path.relpath(p, ROOT)}: start={s}, end={e}")

# Validate XML parsing in res/values and res/values-fa
for folder in ("app/src/main/res/values", "app/src/main/res/values-fa", "app/src/main/res/xml"):
    full = os.path.join(ROOT, folder)
    if not os.path.isdir(full):
        continue
    for fn in os.listdir(full):
        if fn.endswith(".xml"):
            try:
                ET.parse(os.path.join(full, fn))
            except Exception as ex:
                errors.append(f"Invalid XML in {folder}/{fn}: {ex}")

if errors:
    print("FORK VERIFICATION FAILED:")
    for err in errors:
        print(f"  - {err}")
    sys.exit(1)

print("OK: All 1code harness fork hooks, owned files, markers, and XML resources verified!")
