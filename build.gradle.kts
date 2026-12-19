plugins {
    id("com.android.application") version "9.1.1" apply false
    // Align AGP's built-in Kotlin with the Compose compiler.
    id("org.jetbrains.kotlin.android") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
}
