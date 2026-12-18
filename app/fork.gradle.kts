// [FORK-ONLY] 1code harness Gradle overrides.
// All fork-specific build settings live here so app/build.gradle.kts stays minimal.
import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.tasks.Sync

val debugStorePath = providers.environmentVariable("MH_DEBUG_STORE_FILE").orNull
val debugStorePassword = providers.environmentVariable("MH_DEBUG_STORE_PASSWORD").orNull
val debugKeyAlias = providers.environmentVariable("MH_DEBUG_KEY_ALIAS").orNull
val debugKeyPassword = providers.environmentVariable("MH_DEBUG_KEY_PASSWORD").orNull
val hasDebugSigning = listOf(
    debugStorePath,
    debugStorePassword,
    debugKeyAlias,
    debugKeyPassword,
).all { !it.isNullOrBlank() }

val generatedForkRuntimeAssets = layout.buildDirectory.dir("generated/runtime-assets")
val prepareBundledAgentAssets = tasks.register<Sync>("prepareBundledAgentAssets") {
    // Online APK ships with NO embedded runtime/agent bundles.
    // Core + agents download on demand during setup.
    into(generatedForkRuntimeAssets.map { it.dir("shared/runtime") })
}

extensions.configure<ApplicationExtension>("android") {
    defaultConfig {
        applicationId = "com.hamaz.mobileharness"
        targetSdk = 36
        versionCode = 69
        versionName = "1.0.68"
        providers.gradleProperty("appVersionCode").orNull?.toIntOrNull()?.let { versionCode = it }
        providers.gradleProperty("appVersionName").orNull?.let { versionName = it }
    }

    signingConfigs {
        if (hasDebugSigning) {
            create("stableDebug") {
                storeFile = rootProject.file(checkNotNull(debugStorePath))
                storePassword = checkNotNull(debugStorePassword)
                keyAlias = checkNotNull(debugKeyAlias)
                keyPassword = checkNotNull(debugKeyPassword)
            }
        }
    }

    sourceSets.getByName("main").assets.srcDir(generatedForkRuntimeAssets.map { it.dir("shared") })

    buildTypes {
        debug {
            if (hasDebugSigning) {
                signingConfig = signingConfigs.getByName("stableDebug")
            }
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(prepareBundledAgentAssets) }

tasks.matching { it.name.contains("lint", ignoreCase = true) }
    .configureEach { dependsOn(prepareBundledAgentAssets) }
