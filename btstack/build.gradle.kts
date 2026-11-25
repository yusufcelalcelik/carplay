import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
}

// Pure JVM Bluetooth host stack (HCI / L2CAP / SDP / RFCOMM / Android Auto wireless handshake).
// No Android dependencies, so the same code runs on the head unit and on a Mac against a real
// dongle through the libusb bridge in tools/btdongle.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

application {
    mainClass.set("com.andrerinas.openheadunit.btstack.harness.HarnessMainKt")
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

// Hot reload support (scripts/fiorino-hot-bt.sh): the classes to dex, and the jars they need to resolve against.
tasks.register("hotClasspath") {
    val cp = configurations.named("runtimeClasspath")
    val out = layout.buildDirectory.file("hot/classpath.txt")
    inputs.files(cp)
    outputs.file(out)
    doLast {
        out.get().asFile.apply { parentFile.mkdirs(); writeText(cp.get().files.joinToString("\n") { it.absolutePath }) }
    }
}
