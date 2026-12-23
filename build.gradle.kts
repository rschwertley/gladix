// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.gms) apply false
    // Declared here (classpath only) so subprojects can apply it below. apply false = not applied to root.
    alias(libs.plugins.detekt) apply false
}

// Headless Kotlin static analysis applied to EVERY module (:app, :common, :deezer-extension). This is the
// ONLY static analyzer that covers the Kotlin/JVM :deezer-extension and the KMP :common — neither has an
// Android Lint task. Left at Detekt's DEFAULT config: PSI-only (no type resolution), which is fast and
// structurally immune to the IDE "Inspect Code" reified-generic/@OptIn type-inference hang (detekt is a
// batch parser, not the IDE's incremental inference engine). Run: `./gradlew detekt` (all modules) or
// `./gradlew :deezer-extension:detekt` (one). Reports: <module>/build/reports/detekt/detekt.{html,xml}.
// 1.23.8 cannot run on JDK 25 (detekt#9772, fixed only in 2.0), so run it on JDK 17: `./gradlew detekt "-Dorg.gradle.java.home=C:/Users/rschw/.jdks/ms-17.0.19"`.
// If Gradle's configuration cache / project-isolation ever rejects this cross-project block, the equivalent
// fallback is to add `alias(libs.plugins.detekt)` to each module's own plugins{} block instead.
subprojects {
    apply(plugin = "io.gitlab.arturbosch.detekt")
}

// [2026-12-23] Kotlin 2.5's unused-return-value warning is OFF in every module (the user's decision). It is on by default since
// 2.5 and gave 181 warnings, 160 of them a runCatching used on purpose to swallow a failure, which would hide a real warning.
// The rest were getOrThrow / ifEmpty { throw } style calls, used for the throw.
// A compiler flag, not a Gradle property: if a Kotlin bump renames it, the warnings simply come back. Values, from the 2.5.0
// compiler: check, full, disable, default.
subprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
        compilerOptions.freeCompilerArgs.add("-Xreturn-value-checker=disable")
    }
}