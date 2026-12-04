plugins {
    application
    `java-library`
    kotlin("jvm")
    kotlin("plugin.serialization")
}

application {
    applicationName = "mytop-container-agent"
    mainClass.set("dev.droidtop.shared.containers.agent.MainKt")
}

distributions {
    main {
        contents {
            from(rootProject.layout.projectDirectory.dir("tools")) {
                include("check-running-compartments.py", "view-compartment.py", "view-compartment-graphics.py")
                into("share/mytop-container-agent")
            }
        }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":engine-contract"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
