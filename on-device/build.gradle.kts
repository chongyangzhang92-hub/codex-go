/* Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0 */
import java.security.MessageDigest

plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "ai.sol.next.gemma"
    compileSdk = 36
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/litert/jniLibs"))
}

kotlin { jvmToolchain(17) }

// Google ships Java 25 bytecode. Build the matching upstream Kotlin API from source
// so Android self-builds keep using the project's existing JDK 17, Kotlin and D8.
val nativeLiteRt by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    nativeLiteRt("com.google.ai.edge.litertlm:litertlm-android:0.21.0@aar")
    nativeLiteRt("com.google.ai.edge.litert:litert-ynnpack:2.5.0@aar")
    nativeLiteRt("com.google.ai.edge.litert:litert-gpu:2.5.0@aar")
    implementation("org.jetbrains.kotlin:kotlin-reflect:2.1.20")
    implementation(libs.kotlinx.coroutines.android)
    implementation("com.google.code.gson:gson:2.11.0")
}

val hashes = mapOf(
    "litertlm-android-0.21.0.aar" to "d1a875b6087d9eacbc9bc08a8e516f3a4165184ab65b0a31cb4dfc22f086650b",
    "litert-ynnpack-2.5.0.aar" to "65caeba494f78e7e7181a708eb670a4cd8ac7366b4e136e5f0ffbe1f0ce9aff4",
    "litert-gpu-2.5.0.aar" to "9556fb717c5b250be58ec49ddfc7f8e50b987ebc085ccaa11ee0a05b57a77cd6"
)

val prepareLiteRt by tasks.registering(Sync::class) {
    inputs.files(nativeLiteRt)
    inputs.property("hashes", hashes)
    from({ nativeLiteRt.files.map { zipTree(it) } }) {
        include("jni/arm64-v8a/*.so", "jni/x86_64/*.so")
        eachFile { path = path.removePrefix("jni/") }
        includeEmptyDirs = false
    }
    duplicatesStrategy = DuplicatesStrategy.FAIL
    into(layout.buildDirectory.dir("generated/litert/jniLibs"))
    doFirst {
        check(nativeLiteRt.files.map { it.name }.toSet() == hashes.keys)
        nativeLiteRt.files.forEach { file ->
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    md.update(buffer, 0, read)
                }
            }
            check(md.digest().joinToString("") { "%02x".format(it) } == hashes[file.name]) {
                "Unexpected LiteRT artifact " + file.name
            }
        }
    }
}

tasks.named("preBuild").configure { dependsOn(prepareLiteRt) }
