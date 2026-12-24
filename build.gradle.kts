plugins {
    id("com.android.application") version "9.3.1" apply false
    // Declared (not applied) so AGP 9.3.1's built-in Kotlin resolves to the
    // cached 2.4.20 instead of its default 2.2.10.
    id("org.jetbrains.kotlin.android") version "2.4.20" apply false
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }
}
