import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion"))

        testFramework(TestFrameworkType.Platform)
    }
}

intellijPlatform {
    // Names the distribution zip and sandbox plugin directory; defaults to the Gradle project name ("plugin").
    projectName = "RTLume"

    pluginConfiguration {
        id = "dev.rtlume"
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
        }
    }

    pluginVerification {
        // Since 2025.3 (253) there's a single unified IntelliJ IDEA
        // distribution, so "IntelliJ IDEA" doubles as our non-Java-IDE
        // check's baseline; PyCharm (also unified since 253) is the actual
        // non-Java IDE that catches accidental Java-plugin API use
        // (PLAN.md §5).
        ides {
            create(IntelliJPlatformType.IntellijIdea, "2026.2.3")
            create(IntelliJPlatformType.PyCharm, "2026.2.2")
        }
    }
}

