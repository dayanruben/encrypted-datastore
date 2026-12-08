import org.gradle.api.Project
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinDependencyHandler
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSet

fun NamedDomainObjectProvider<KotlinSourceSet>.dependencies(
    handler: KotlinDependencyHandler.() -> Unit,
): Unit = configure { dependencies(handler) }

data class AndroidCompileSdk(val major: Int, val minor: Int?)

fun Project.androidCompileSdk(): AndroidCompileSdk {
    val raw = rootProject.extensions
        .getByType(VersionCatalogsExtension::class.java)
        .named("libs")
        .findVersion("compile-sdk")
        .orElseThrow { error("Missing version 'compile-sdk' in libs.versions.toml") }
        .requiredVersion
    val parts = raw.split('.')
    require(parts.size in 1..2 && parts.all { part -> part.isNotEmpty() && part.all(Char::isDigit) }) {
        "compile-sdk must be <major> or <major>.<minor>, was '$raw'"
    }
    return AndroidCompileSdk(parts[0].toInt(), parts.getOrNull(1)?.toInt())
}

fun Project.defaultKmpAndroidNamespace(): String = when (path) {
    ":encrypted-datastore" -> "$group.datastore.encrypted"
    ":encrypted-datastore-kmp" -> "$group.datastore.encrypted.kmp"
    ":encrypted-datastore-preferences" -> "$group.datastore.encrypted.preferences"
    ":encrypted-datastore:testFixtures" -> "$group.datastore.encrypted.testFixtures"
    else -> error("Please configure the Android namespace for KMP project '$path'")
}
