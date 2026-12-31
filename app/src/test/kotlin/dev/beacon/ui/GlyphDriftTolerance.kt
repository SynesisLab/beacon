package dev.beacon.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage

/**
 * Native Robolectric rasterization can move a few soft-gray glyph pixels between hosts.
 * Keep the established ≤1% tolerance for text-heavy goldens; structural layout changes
 * are orders of magnitude larger and still fail.
 */
fun SemanticsNodeInteraction.captureWithGlyphDriftTolerance(filePath: String) {
    captureRoboImage(
        filePath,
        roborazziOptions = RoborazziOptions(
            compareOptions = RoborazziOptions.CompareOptions(
                resultValidator = { result -> result.pixelDifferences * 100 <= result.pixelCount },
            ),
        ),
    )
}
