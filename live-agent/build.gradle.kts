plugins {
    java
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

tasks.compileJava {
    options.release.set(8)
}

tasks.jar {
    archiveBaseName.set("horizonqa-live-agent")
    archiveVersion.set("")
    manifest {
        attributes(
            "Premain-Class" to "com.gtnewhorizons.horizonqa.live.agent.LiveAgent",
            "Can-Redefine-Classes" to "true"
        )
    }
}
