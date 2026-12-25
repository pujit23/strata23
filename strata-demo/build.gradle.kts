plugins {
    application
}

dependencies {
    implementation(project(":strata-core"))
    implementation(project(":strata-storage"))
}

application {
    mainClass.set("tech.pujit.strata.demo.DemoMain")
    applicationDefaultJvmArgs = listOf(
        "--add-modules", "jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED",
        "-Xmx1g"
    )
}
