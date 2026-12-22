import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(kotlin("test"))
}
tasks.test {
    useJUnitPlatform()
    // The codec tests read the shared fixtures, so a change there must run them again.
    inputs.dir(rootProject.file("protocol"))
}

// The flight core also runs on a desktop, so it must never use Android.
val checkNoAndroid by tasks.registering {
    val sources = fileTree("src") { include("**/*.kt") }
    inputs.files(sources)
    doLast {
        val bad = sources.files.filter { f -> f.readLines().any { Regex("""^\s*import\s+androidx?\.""").containsMatchIn(it) } }
        if (bad.isNotEmpty()) throw GradleException("Android imports in flight/core: " + bad.joinToString { it.name })
    }
}
tasks.named("compileKotlin") { dependsOn(checkNoAndroid) }
