rootProject.name = "mytop-containers"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

include(":arch")
include(":engine-contract")
include(":container-agent")
