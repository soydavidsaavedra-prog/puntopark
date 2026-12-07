import groovy.json.JsonSlurper
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

/**
 * Configuración del cliente (`cliente/cliente.json`): applicationId, versión y servidor.
 * El resto (nombre, colores, logos, tarifas) lo copia tools/cliente/aplicar.py.
 */
@Suppress("UNCHECKED_CAST")
val cliente = JsonSlurper().parse(rootProject.file("cliente/cliente.json")) as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
fun clienteSeccion(nombre: String) = (cliente[nombre] as? Map<String, Any?>).orEmpty()

android {
    namespace = "com.estacionamiento.app"
    compileSdk = 35

    defaultConfig {
        // Único por cliente: dos clientes con el mismo applicationId no conviven en un teléfono.
        applicationId = clienteSeccion("android")["applicationId"] as String
        // Android 8.0: java.time nativo e iconos adaptativos. El equipo de pruebas es API 35.
        minSdk = 26
        targetSdk = 35
        versionCode = (clienteSeccion("android")["versionCode"] as Number).toInt()
        versionName = clienteSeccion("android")["versionName"] as String

        // Servidor de la cuenta del dueño (fase 5). Solo la URL y la *publishable key*;
        // si faltan, la pantalla de cuenta lo indica y el resto de la app no cambia.
        buildConfigField("String", "SUPABASE_URL", buildConfigString(supabaseSetting("SUPABASE_URL", "url")))
        buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", buildConfigString(supabaseSetting("SUPABASE_PUBLISHABLE_KEY", "publishableKey")))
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
        buildConfig = true
    }

    packaging {
        resources {
            // kotlinx-datetime y atomicfu (dependencias de supabase-kt) traen el mismo
            // descriptor de módulos de Java 9; Android no lo usa y repetido rompe el empaquetado.
            excludes += "/META-INF/versions/9/module-info.class"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

/**
 * Lee un valor de configuración de Supabase: variable de entorno, local.properties
 * (excluido de Git) o `cliente/cliente.json` (supabase.url / supabase.publishableKey),
 * en ese orden. Detiene la compilación si alguien intenta incluir una clave secreta:
 * el APK solo puede llevar la publishable key.
 */
fun supabaseSetting(name: String, clienteKey: String): String {
    val local = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val value = (
        System.getenv(name)?.takeIf { it.isNotBlank() }
            ?: local.getProperty(name)?.takeIf { it.isNotBlank() }
            ?: (clienteSeccion("supabase")[clienteKey] as? String)
        ).orEmpty().trim()
    if (value.startsWith("sb_secret_") || value.contains("service_role")) {
        throw GradleException("$name contiene una clave secreta. La app solo admite la publishable key (sb_publishable_…).")
    }
    if (name.endsWith("_KEY") && value.isNotEmpty() && !value.startsWith("sb_publishable_")) {
        throw GradleException("$name debe ser una publishable key (sb_publishable_…).")
    }
    return value
}

fun buildConfigString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

ksp {
    // El esquema exportado se versiona en Git para escribir y probar migraciones.
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":domain"))
    implementation(project(":printer-escpos"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    // Cámara y reconocimiento local (modelos incluidos en el APK, sin descarga ni red).
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode)
    implementation(libs.mlkit.text)

    // Cuenta del dueño (fase 5): Auth y lectura del perfil propio. Sin claves secretas.
    implementation(platform(libs.supabase.bom))
    implementation(libs.supabase.auth)
    implementation(libs.supabase.postgrest)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    // Envío de la cola con la app cerrada. Agrega WAKE_LOCK, RECEIVE_BOOT_COMPLETED y
    // FOREGROUND_SERVICE (autorizados el 22-10-2026).
    implementation(libs.androidx.work.runtime)
    ksp(libs.androidx.room.compiler)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    // Pruebas de diseño en 360×640 dp y con letra grande (sin emulador en CI). No entran al APK de release;
    // ui-test-manifest solo agrega al APK de depuración la actividad vacía que usan las pruebas.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
