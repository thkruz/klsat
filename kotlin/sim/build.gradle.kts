import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

application { mainClass.set("space.klsat.sim.MainKt") }

dependencies {
    implementation(project(":flight:core"))
    implementation(project(":flight:craft"))
    testImplementation(kotlin("test"))
}

// The test picture is shared with the TypeScript port.
tasks.processResources { from("../../assets/test-pattern.jpg") }
tasks.test { useJUnitPlatform() }
