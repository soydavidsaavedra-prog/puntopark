pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

// El módulo Android solo se incluye si hay un Android SDK disponible. Así las
// reglas de negocio se pueden compilar y probar en entornos sin SDK (p. ej. el
// contenedor de desarrollo). En GitHub Actions el SDK siempre está presente.
val androidSdkAvailable: Boolean = run {
    if (providers.gradleProperty("skipAndroid").isPresent) return@run false
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!env.isNullOrBlank()) return@run true
    val local = file("local.properties")
    local.exists() && local.readLines().any { it.trim().startsWith("sdk.dir=") }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (androidSdkAvailable) google()
        mavenCentral()
    }
}

rootProject.name = "SistemaEstacionamiento"

// Módulos Kotlin/JVM puros: no dependen de Android y se prueban en cualquier JVM.
include(":core")
include(":domain")
include(":printer-escpos")

gradle.extra["androidSdkAvailable"] = androidSdkAvailable

if (androidSdkAvailable) {
    include(":app")
} else {
    logger.warn("Android SDK no encontrado: se omite el módulo :app (solo módulos JVM).")
}
