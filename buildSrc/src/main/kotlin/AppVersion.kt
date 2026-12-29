import org.gradle.api.Project

/** The version name every platform ships under: `mahlune.versionName` in gradle.properties. */
fun Project.appVersionName(): String = providers.gradleProperty("mahlune.versionName").get()

/** The version code every platform ships under: `mahlune.versionCode` in gradle.properties. */
fun Project.appVersionCode(): Int = providers.gradleProperty("mahlune.versionCode").get().toInt()
