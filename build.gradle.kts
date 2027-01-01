// Root: plugins declared in settings.gradle.kts (aligned versions).
tasks.register<Delete>("clean") { delete(rootProject.layout.buildDirectory) }
