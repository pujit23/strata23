plugins {
    alias(libs.plugins.jmh)
}

dependencies {
    jmh(rootProject.libs.jmh.core)
    jmhAnnotationProcessor(rootProject.libs.jmh.generator.annprocess)
}

jmh {
    jvmArgs.addAll(
        listOf(
            "--add-modules", "jdk.incubator.vector",
            "--enable-native-access=ALL-UNNAMED",
            "-Xmx1g"
        )
    )
    warmupIterations.set(3)
    iterations.set(5)
    fork.set(2)
}
