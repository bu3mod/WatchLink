// Versions follow the official compatibility tables and match the stack
// already verified together:
// AGP 9.1.1 + Gradle 9.3.1 + Kotlin 2.4.20, Compose BOM 2026.11.01
// (material3 1.5.0, the first stable line with the full Material 3
// Expressive API surface).
plugins {
    id("com.android.application") version "9.1.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}
