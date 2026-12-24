pluginManagement {
    repositories { mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}
rootProject.name = "klsat"
include(":flight:core", ":flight:craft", ":flight:sim")

// The project names stay :flight:*; the code is in kotlin/.
project(":flight").projectDir = file("kotlin")
project(":flight:core").projectDir = file("kotlin/core")
project(":flight:craft").projectDir = file("kotlin/craft")
project(":flight:sim").projectDir = file("kotlin/sim")
