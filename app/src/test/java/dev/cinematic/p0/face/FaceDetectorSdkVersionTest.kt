package dev.cinematic.p0.face

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class FaceDetectorSdkVersionTest {
    @Test fun sdkVersionMatchesMlKitDependency() {
        val declaration = Regex(
            """^\s*implementation\("com\.google\.android\.gms:play-services-mlkit-face-detection:([^"]+)"\)\s*(?://.*)?$""",
            RegexOption.MULTILINE,
        )
        val versions = declaration.findAll(File("build.gradle.kts").readText())
            .map { it.groupValues[1] }
            .toList()
        assertEquals("Expected one ML Kit face detection dependency in app/build.gradle.kts", 1, versions.size)
        assertEquals(
            "Keep FaceDetectorConfig.SDK_VERSION in sync with the ML Kit face detection dependency",
            versions.single(),
            FaceDetectorConfig.SDK_VERSION,
        )
    }
}
