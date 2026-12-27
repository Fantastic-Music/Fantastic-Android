import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_27)
    }
}

val generatedLicenseAssets = layout.buildDirectory.dir("generated/licenseAssets")
val privateMemoryJniPath = providers.gradleProperty("privateAppleMemoryJniDir").orNull
val generatedFontAssets = layout.buildDirectory.dir("generated/fullFonts")
val pingFangFile = rootProject.file(providers.gradleProperty("pingFangFile")
    .getOrElse(".gradle/font-input/pingfang_ui_vf.ttc"))

android {
    namespace = "io.github.kid141252010.fantastic"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = "28.2.13676358"
    // AGP 9 forbids Provider in SourceSet APIs; preBuild already depends on copyProjectLicense.
    sourceSets.getByName("main").assets.srcDir(generatedLicenseAssets.get().asFile)
    // Explicit anonymous shared-buffer transport only; no Apple protocol code lives in JNI.
    privateMemoryJniPath?.let { path ->
        val memoryJni = rootProject.file(path)
        require(memoryJni.resolve("arm64-v8a/libfantastic_apple_memory.so").let { it.isFile && it.length() > 0 }) {
            "Apple shared-memory arm64 transport is missing or empty"
        }
        val libraries = memoryJni.walkTopDown().filter { it.isFile && it.extension == "so" }.toList()
        require(libraries.all { it.name == "libfantastic_apple_memory.so" }) {
            "privateAppleMemoryJniDir may contain only shared-memory transport libraries"
        }
        sourceSets.getByName("main").jniLibs.srcDir(memoryJni)
        packaging.jniLibs.keepDebugSymbols += libraries.map { "**/${it.relativeTo(memoryJni).invariantSeparatorsPath}" }
    }
    flavorDimensions += "fonts"
    productFlavors {
        create("full") { dimension = "fonts" }
        create("lite") { dimension = "fonts" }
    }
    sourceSets.getByName("full").assets.srcDir(generatedFontAssets.get().asFile)
    androidResources.noCompress += listOf("ttc", "ttf")

    defaultConfig {
        applicationId = "io.github.kid141252010.fantastic"
        minSdk = 31
        targetSdk = 37
        // Keep base and region/script-specific resources for every supported app language.
        resourceConfigurations += listOf("zh", "en", "en-rUS", "b+zh+Hans+CN", "b+zh+Hant+HK", "b+zh+Hant+TW")
        val releaseVersionCode = 342
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt()?.coerceAtLeast(releaseVersionCode) ?: releaseVersionCode
        versionName = "2.18.10"
        // 设置页「歌词诊断」显示构建对应的提交，便于确认手机上装的是哪个 nightly
        buildConfigField("String", "GIT_SHA", "\"${(System.getenv("GITHUB_SHA") ?: "local").take(7)}\"")
    }

    // 固定的调试签名（仓库里的 app/debug.keystore），每次 CI 构建签名一致，新包能直接覆盖安装。
    // 这把密钥是公开的，只用于调试版。发行包由专用密钥单独签名。
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_27
        targetCompatibility = JavaVersion.VERSION_27
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}
// Lite builds need only the shared manifest, never the private build input.
val prepareFullFonts by tasks.registering {
    val manifest = file("src/main/assets/am-fonts/manifest.json")
    val fonts = file("src/full/assets/am-fonts")
    val output = generatedFontAssets.map { it.file("am-fonts/pingfang_ui_vf.ttc") }
    inputs.files(manifest, pingFangFile)
    inputs.dir(fonts)
    outputs.file(output)
    doLast {
        val pack = JsonSlurper().parse(manifest) as Map<*, *>
        val specs = pack["fonts"] as List<*>
        val sources = fonts.listFiles()!!.associateBy { it.name } + ("pingfang_ui_vf.ttc" to pingFangFile)
        check(specs.size == pack["count"] && sources.size == specs.size &&
            specs.map { (it as Map<*, *>)["file"] }.toSet() == sources.keys) { "Incomplete Full font pack" }
        val buffer = ByteArray(64 * 1024)
        for (spec in specs) {
            spec as Map<*, *>
            val source = sources.getValue(spec["file"] as String)
            val digest = MessageDigest.getInstance("SHA-256")
            source.inputStream().use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            check(source.length() == (spec["bytes"] as Number).toLong() &&
                HexFormat.of().formatHex(digest.digest()) == spec["sha256"]) { "Invalid font: ${source.name}" }
        }
        pingFangFile.copyTo(output.get().asFile, overwrite = true)
    }
}

tasks.matching { it.name.startsWith("preFull") && it.name.endsWith("Build") }.configureEach {
    dependsOn(prepareFullFonts)
}

val verifyAppleMemoryTransport by tasks.registering {
    group = "verification"
    description = "Require the protocol-free shared-buffer transport for Debug and Release."
    doLast {
        check(privateMemoryJniPath != null) {
            "Supply -PprivateAppleMemoryJniDir containing arm64-v8a/libfantastic_apple_memory.so. " +
                "Build the protocol-free source with tools/build_apple_memory.py first."
        }
    }
}

tasks.register<Copy>("copyProjectLicense") {
    from(rootProject.file("LICENSE"))
    into(generatedLicenseAssets)
}
tasks.register<Copy>("copyThirdPartyLicenses") {
    from(rootProject.file("native/vendor/temari/LICENSE")) { rename { "temari.txt" } }
    from(rootProject.file("native/vendor/alac/LICENSE")) { rename { "alac.txt" } }
    into(rootProject.file("app/src/main/assets/licenses"))
}


tasks.named("preBuild").configure {
    dependsOn("copyProjectLicense", "copyThirdPartyLicenses")
    dependsOn(verifyAppleMemoryTransport)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    val room = "2.8.5"
    implementation("androidx.room:room-runtime:$room")
    implementation("androidx.room:room-ktx:$room")
    ksp("androidx.room:room-compiler:$room")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt.coil3:coil-compose:3.0.4")
    // 玻璃效果：背后内容模糊（API 31+ RenderEffect，低版本退化为半透明底色）
    implementation("dev.chrisbanes.haze:haze:1.1.1")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.0.4")
    // Phrase-boundary hints for native lyric wrapping; Unicode legality remains in Android ICU.
    implementation("com.google.budoux:budoux:0.10.5")

    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("net.sf.kxml:kxml2:2.3.0")
}
