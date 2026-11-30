plugins {
    id("com.android.application") version "9.3.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.10" apply false
}

// Build output lives off the system disk. MUX_BUILD_ROOT is set by build.sh;
// without it Gradle's default (./build) is used, so a plain IDE import works.
System.getenv("MUX_BUILD_ROOT")?.let { root ->
    allprojects {
        layout.buildDirectory.set(file("$root/out/${project.name}"))
    }
}
