import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    api(project(":flight:core"))
    testImplementation(kotlin("test"))
}
// The profiles are shared with the TypeScript port.
tasks.processResources { from("../../profiles") { into("space/klsat/craft/profiles") } }
tasks.test {
    useJUnitPlatform()
    // The tests read the shared cases, so a changed case has to run them again.
    inputs.dir(file("../../conformance"))
}
