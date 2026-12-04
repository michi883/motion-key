plugins {
    id("com.android.application") version "9.3.1" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false
}

// Fail with an actionable message instead of a wall of AGP/Kotlin stack traces
// when Gradle is running on the wrong JDK. AGP 8.6 needs 17 or newer.
val runningJava = JavaVersion.current()
if (runningJava < JavaVersion.VERSION_17) {
    throw GradleException(
        """
        MotionKey needs JDK 17 or newer to build; Gradle is running on $runningJava
        (${System.getProperty("java.home")}).

        Fix it one of these ways:
          - Android Studio: Settings > Build Tools > Gradle > Gradle JDK > 17
          - Command line:   export JAVA_HOME=/path/to/jdk-17 && ./gradlew ...
          - No JDK 17 yet:  download Temurin 17 from https://adoptium.net
        """.trimIndent()
    )
}
