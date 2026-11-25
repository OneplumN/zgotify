import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.zgotify.app"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Both clients compile the same personal storage and delivery implementation.
kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    sourceSets.getByName("main").kotlin.apply {
        srcDir("../android/app/src/main/java")
        include(
            "com/zgotify/app/Api.kt",
            "com/zgotify/app/ApiInboxRemote.kt",
            "com/zgotify/app/GuardedInboxRemote.kt",
            "com/zgotify/app/InboxSync.kt",
            "com/zgotify/app/MessageCache.kt",
            "com/zgotify/app/RoomMessageCache.kt",
            "com/zgotify/app/ProfileStore.kt",
            "com/zgotify/app/BackgroundNotifications.kt",
            "com/zgotify/app/NotificationReceiverService.kt",
        )
    }
}

ksp { arg("room.schemaLocation", "$projectDir/../android/app/schemas") }

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
}
