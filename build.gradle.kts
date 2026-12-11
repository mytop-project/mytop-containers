plugins {
    kotlin("jvm") version "2.2.21" apply false
    // Every module's public API is a checked-in dump (<module>/api/<module>.api), the library's published spec;
    // apiCheck fails on any difference, and droidtop-platforms' library-spec job adds the version rule.
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.2"
}

// Every module is plain JVM (the standard library only), so its tests run on a build machine with no device and no
// Android SDK, and the code builds for droidtop on Android and for Pythia and droidtop on Linux alike.
subprojects {
    group = "dev.droidtop.shared"
    version = rootProject.property("lib.version") as String
}
