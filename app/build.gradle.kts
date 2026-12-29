import java.net.HttpURLConnection
import java.security.MessageDigest
import java.net.URL
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.detekt)
    id("jacoco")
}

// Mihomo core is kept out of git and downloaded at build time.
// Pinned version + sha256 live in gradle/mihomo-core.properties.
val coreProperties = Properties().apply {
    val file = rootProject.file("gradle/mihomo-core.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val coreVersion = coreProperties.getProperty("version")
    ?: throw GradleException("gradle/mihomo-core.properties is missing version")
val buildAbis = if (coreProperties.getProperty("test.arm64Only") == "true") {
    listOf("arm64-v8a")
} else {
    listOf("arm64-v8a", "armeabi-v7a", "x86_64")
}
val coreCacheDir = rootProject.layout.projectDirectory.dir(".mihomo-core-cache")
val aptabaseAppKey = (project.findProperty("APTABASE_APP_KEY") as String?)
    ?: System.getenv("APTABASE_APP_KEY").orEmpty()

fun String.asBuildConfigString(): String =
    "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""

val downloadMihomoCore by tasks.registering {
    group = "build"
    description = "Downloads the pinned mihomo core binary and geo databases into the app module"
    doLast {
        fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }

        fun download(url: String, dest: File, expectedSha: String?, minSize: Long = 1_000_000) {
            logger.lifecycle("Mihomet: downloading ${dest.name}…")
            dest.parentFile.mkdirs()
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 120000
            connection.instanceFollowRedirects = true
            try {
                connection.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
            } finally {
                connection.disconnect()
            }
            if (expectedSha != null) {
                val actual = sha256(dest)
                if (!actual.equals(expectedSha, ignoreCase = true)) {
                    dest.delete()
                    throw GradleException(
                        "Checksum mismatch for ${dest.name}: expected $expectedSha, got $actual. " +
                            "If upstream published a new artifact, update gradle/mihomo-core.properties."
                    )
                }
            } else if (dest.length() < minSize) {
                dest.delete()
                throw GradleException("Downloaded ${dest.name} looks truncated (${dest.length()} bytes).")
            }
        }

        // Core binary: Mihomet patched core (non-root TUN fix,
        // see the mihomet/core repository: patch + reproducible build script).
        // Published as raw (non-gzip) libmihomo-<abi>.so on the mihomet GitHub release,
        // verified by sha256 of the .so itself.
        buildAbis.forEach { abi ->
            val target = layout.projectDirectory.file("src/main/jniLibs/$abi/libmihomo.so").asFile
            val expectedSize = coreProperties.getProperty("size.$abi")?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: throw GradleException("gradle/mihomo-core.properties is missing a valid size.$abi")
            val expectedSha = coreProperties.getProperty("checksum.$abi")
                ?: throw GradleException("gradle/mihomo-core.properties is missing checksum.$abi")
            if (target.isFile && target.length() == expectedSize &&
                sha256(target).equals(expectedSha, ignoreCase = true)) {
                return@forEach
            }
            val so = coreCacheDir.file("libmihomo-$abi-$coreVersion.so").asFile
            if (!so.isFile || so.length() != expectedSize || !sha256(so).equals(expectedSha, ignoreCase = true)) {
                download(
                    "https://github.com/mihomet/core/releases/download/$coreVersion/libmihomo-$abi.so",
                    so,
                    expectedSha
                )
            }
            if (so.length() != expectedSize) {
                so.delete()
                throw GradleException("Core size mismatch for $abi (expected $expectedSize bytes).")
            }
            target.parentFile.mkdirs()
            so.copyTo(target, overwrite = true)
            logger.lifecycle("Mihomet: installed libmihomo.so ($abi) from core $coreVersion")
        }

        // Geo databases drive ROUTING decisions (a poisoned geosite steers bank/work
        // domains through the proxy), so every download is verified against the
        // .sha256sum published in the SAME MetaCubeX release: download corruption is
        // caught, while upstream republishes stay self-healing (fresh file + fresh
        // checksum travel together; trusting MetaCubeX upstream is the same trust
        // assumption as the rest of the build).
        mapOf("geoip.metadb" to "geoip", "geosite.dat" to "geosite").forEach { (fileName, _) ->
            val target = layout.projectDirectory.file("src/main/assets/$fileName").asFile
            if (target.isFile && target.length() > 1_000_000) {
                return@forEach
            }
            val cached = coreCacheDir.file(fileName).asFile
            if (!cached.isFile || cached.length() < 1_000_000) {
                val geoBase = "https://github.com/MetaCubeX/meta-rules-dat/releases/latest/download"
                val sumFile = coreCacheDir.file("$fileName.sha256sum").asFile
                download("$geoBase/$fileName.sha256sum", sumFile, null, minSize = 16)
                val published = sumFile.readText().trim().split(Regex("\\s+")).first()
                download("$geoBase/$fileName", cached, published)
            }
            target.parentFile.mkdirs()
            cached.copyTo(target, overwrite = true)
            logger.lifecycle("Mihomet: installed assets/$fileName (checksum verified)")
        }
    }
}

tasks.named("preBuild") { dependsOn(downloadMihomoCore) }

android {
    namespace = "org.mihomet.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.mihomet.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 28
        versionName = "1.4.1"

        // Empty by default: analytics stays disabled until the user opts in and
        // the build supplies an Aptabase app key.
        buildConfigField("String", "APTABASE_APP_KEY", aptabaseAppKey.asBuildConfigString())
        // Opt in only with a verified pin. Executable admission also checks the exact revision.
        buildConfigField("boolean", "XRAY_USE_IP", coreProperties.getProperty(
            "capability.mihomet.direct.xray-use-ip", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_DNS_ORDER", coreProperties.getProperty(
            "capability.mihomet.dns.xray-order", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_DNS_SCOPES", coreProperties.getProperty(
            "capability.mihomet.dns.xray-scopes", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_DNS_TIMEOUT_MS", coreProperties.getProperty(
            "capability.mihomet.dns.xray-timeout-ms", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_DNS_SKIP_FALLBACK", coreProperties.getProperty(
            "capability.mihomet.dns.xray-skip-fallback", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_DNS_SCOPED_HOSTS", coreProperties.getProperty(
            "capability.mihomet.dns.xray-scoped-hosts", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_ROUTING_IPS", coreProperties.getProperty(
            "capability.mihomet.routing.xray-ips", "0"
        ).let { (it == "1").toString() })
        buildConfigField("boolean", "XRAY_ROUTING_SCOPES", coreProperties.getProperty(
            "capability.mihomet.routing.xray-scopes", "0"
        ).let { (it == "1").toString() })
        buildConfigField("boolean", "LOCAL_SNIFF", coreProperties.getProperty(
            "capability.mihomet.local.xray-sniff", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "LOCAL_SPLIT", coreProperties.getProperty(
            "capability.mihomet.local.split-ports", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "LOCAL_DNS", coreProperties.getProperty(
            "capability.mihomet.local.original-dns", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "LOCAL_AUTH", coreProperties.getProperty(
            "capability.mihomet.local.auth-associate", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_WS_HEARTBEAT", coreProperties.getProperty(
            "capability.mihomet.ws.xray-heartbeat", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_KEEP_ALIVE", coreProperties.getProperty(
            "capability.mihomet.tcp.xray-keep-alive", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_FRAGMENT", coreProperties.getProperty(
            "capability.mihomet.tls.xray-fragment", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_MUX", coreProperties.getProperty(
            "capability.mihomet.vless.xray-mux", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "REALITY_SPIDER_PATH", coreProperties.getProperty(
            "capability.mihomet.reality.spider-path", "0"
        ).equals("1").toString())
        buildConfigField("boolean", "XRAY_BITTORRENT", coreProperties.getProperty(
            "capability.mihomet.routing.xray-bittorrent", "0"
        ).equals("1").toString())
        buildConfigField("String", "MIHOMO_CORE_VERSION", coreVersion.removePrefix("core-").asBuildConfigString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ABIs are governed by splits.abi below (ndk.abiFilters is illegal
        // alongside it). The three ABIs must stay in sync with
        // downloadMihomoCore, which fetches a libmihomo.so per ABI.
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // CI release signing: provided via KEYSTORE_* environment variables.
            // Local builds without the variables produce an UNSIGNED release APK
            // (never silently debug-signed — debug keys are public knowledge).
            val keystoreFile = System.getenv("KEYSTORE_FILE")
            if (keystoreFile != null) {
                signingConfig = signingConfigs.create("ciRelease") {
                    storeFile = file(keystoreFile)
                    storePassword = System.getenv("KEYSTORE_PASSWORD")
                    keyAlias = System.getenv("KEY_ALIAS")
                    keyPassword = System.getenv("KEY_PASSWORD")
                }
            }
            // else: no signingConfig -> app-release-unsigned.apk
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }


    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Audit P2.10: one APK per ABI instead of a ~72 MB fat APK — the bundled
    // mihomo core is tens of MB per ABI, so a universal APK pays that cost
    // three times. downloadMihomoCore still installs all three .so into
    // jniLibs at preBuild; each APK keeps defaultConfig.versionCode.
    splits {
        abi {
            isEnable = true
            reset()
            include(*buildAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    // JVM unit tests hit android.util.Log on the SecretsCipher decrypt-error
    // path; unmocked framework methods return defaults instead of throwing.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Audit P2.7: lint runs in CI and FAILS on new issues only — every issue
    // present at adoption time is frozen in lint-baseline.xml (18 errors /
    // 89 warnings at adoption, see the file for the breakdown). Regenerate
    // with `./gradlew :app:updateLintBaseline` when debt is actually fixed.
    lint {
        baseline = file("lint-baseline.xml")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
            // Core hashes and owned-image admission require the exact release bytes.
            keepDebugSymbols += "**/libmihomo.so"
        }
    }

    // Room migration tests (audit P1.3) run with MigrationTestHelper over the
    // exported schemas — expose app/schemas as androidTest assets.
    sourceSets {
        getByName("androidTest") {
            assets.srcDir("$projectDir/schemas")
            assets.srcDir("$projectDir/src/test/resources/xray-public")
            assets.srcDir("$projectDir/src/test/resources")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Audit P2.7: minimal detekt config (sizes, unused imports, exceptions).
// Pre-existing violations are frozen in the baseline; only new ones fail.
detekt {
    config.setFrom(files("$rootDir/config/detekt.yml"))
    baseline = file("$rootDir/config/detekt-baseline.xml")
    buildUponDefaultConfig = true
    parallel = true
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    
    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.graphics.shapes)
    implementation(libs.material.kolor)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    // Koin
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)

    // Ktor Client & WebSockets
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // WorkManager (background subscription refresh)
    implementation(libs.androidx.work.runtime.ktx)

    // LibSu (Root)
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)

    // YAML & Coil
    implementation(libs.snakeyaml)
    implementation(libs.coil.compose)

    // QR codes (subscription sharing)
    implementation(libs.zxing.core)

    // Optional, explicitly opt-in analytics. The tracker does not initialize it
    // when APTABASE_APP_KEY is absent or the user has not enabled analytics.
    implementation(libs.aptabase.kotlin) {
        // The published SDK declares an unused test monitor as a runtime
        // dependency; it shadows Espresso's monitor in the app under test.
        exclude(group = "androidx.test", module = "monitor")
    }

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.ui.tooling)
}

// Unit-test coverage report (CI uploads it as an artifact; no hard gate — the
// Android-bound service/UI layers are covered by instrumented tests instead).
jacoco {
    toolVersion = "0.8.12"
}
tasks.register("jacocoUnitTestReport", JacocoReport::class) {
    dependsOn("testDebugUnitTest")
    group = "verification"
    outputs.upToDateWhen { false }
    executionData(fileTree(layout.buildDirectory.dir("jacoco")) { include("**/*.exec") })
    sourceDirectories.setFrom(files("$projectDir/src/main/kotlin"))
    classDirectories.setFrom(
        fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
            exclude(
                "**/*Test*.*",
                "**/di/**",
                "**/*_Factory*.*",
                "**/*\$Injector*.*",
                "**/R.class", "**/R\$*.class", "**/BuildConfig.*",
                "**/*_Impl\$*.*", "**/*\$serializer*.*",
                "dagger/**", "hilt_aggregated_deps/**"
            )
        }
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/html"))
    }
}
