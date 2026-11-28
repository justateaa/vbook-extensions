import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val buildMinute = (System.currentTimeMillis() / 60_000L).toInt()

android {
    namespace = "com.zerotts.reader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.zerotts.reader"
        minSdk = 26
        targetSdk = 34
        // Tự tăng theo phút build, để auto update luôn thấy bản mới hơn mà không phải
        // nhớ sửa số. Phút kể từ 1970 còn vừa Int tới năm ~6000.
        versionCode = buildMinute
        versionName = "0.2." + SimpleDateFormat("yyMMdd.HHmm").format(Date(buildMinute * 60_000L))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
}

/**
 * Build APK rồi đặt vào backend/releases để app trên điện thoại tự cập nhật:
 *   ./gradlew publishUpdate
 * Ghi APK trước, latest.json sau: app đọc latest.json mới mà APK còn cũ thì sha256
 * lệch, nó bỏ qua và thử lại lần sau, không cài nhầm.
 */
tasks.register("publishUpdate") {
    dependsOn("assembleDebug")
    val apk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
    val outDir = rootProject.layout.projectDirectory.dir("../backend/releases").asFile
    val code = buildMinute
    val name = android.defaultConfig.versionName
    doLast {
        val src = apk.get().asFile
        outDir.mkdirs()
        val tmp = File(outDir, "zerotts.apk.tmp")
        src.copyTo(tmp, overwrite = true)
        val dst = File(outDir, "zerotts.apk")
        if (!tmp.renameTo(dst)) {
            dst.delete()
            check(tmp.renameTo(dst)) { "không đổi tên được $tmp" }
        }
        val md = MessageDigest.getInstance("SHA-256")
        dst.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        File(outDir, "latest.json").writeText(
            """{"versionCode": $code, "versionName": "$name", "size": ${dst.length()}, "sha256": "$sha"}""" + "\n",
        )
        println("Đã phát hành $name (versionCode $code), ${dst.length()} byte -> $outDir")
    }
}
