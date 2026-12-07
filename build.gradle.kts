// Los plugins se cargan en el classpath raíz para que AGP, Kotlin, KSP y el
// compilador de Compose compartan el mismo classloader. AGP solo se añade
// cuando hay Android SDK (ver settings.gradle.kts): sin SDK no se puede
// descargar de Google Maven ni compilar el módulo :app.
buildscript {
    val androidSdkAvailable = gradle.extra["androidSdkAvailable"] as Boolean
    repositories {
        if (androidSdkAvailable) google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        // Versiones comprobadas juntas (AGP 8.7.3 + Gradle 8.11.1 + Kotlin 2.0.21
        // ya compilaron la demo mpt-ii-printer-demo en GitHub Actions).
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21")
        if (androidSdkAvailable) {
            classpath("com.android.tools.build:gradle:8.7.3")
            classpath("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.0.21")
            classpath("com.google.devtools.ksp:symbol-processing-gradle-plugin:2.0.21-1.0.28")
        }
    }
}
