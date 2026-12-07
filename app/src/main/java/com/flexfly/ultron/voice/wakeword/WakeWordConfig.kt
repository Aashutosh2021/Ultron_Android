package com.flexfly.ultron.voice.wakeword

/**
 * Immutable configuration for the openWakeWord detection engine.
 *
 * All parameters are configurable to prevent hardcoded magic numbers.
 */
data class WakeWordConfig(
    // ultron_bundled.onnx = the custom-trained "Ultron" classifier with weights
    // merged into a single file (no external .onnx.data). It is an IR-10 export —
    // ONNX Runtime must be >= 1.19 (see build.gradle.kts).
    val modelPath: String = "ultron_bundled.onnx",
    // measured on-device (yesi nannnu log dump, Oct 17): user's Indian-accent "Ultron"
    // scores 0.03-0.09 typically (one lucky 0.65). 0.25 missed ~85% of attempts.
    // Baseline room noise = ~0.008, normal speech = 0.03-0.09. 0.05 keeps the wake
    // word reachable; if it over-triggers in normal chatter, raise to 0.07.
    val wakeThreshold: Float = 0.05f, // Confidence threshold for wake word trigger
    val cooldownMs: Long = 2000L, // Cooldown duration to prevent duplicate triggers
    val inferenceWindowMs: Long = 1280L, // Sliding window duration in ms
    val sampleRate: Int = 16000,
    val hopSizeMs: Long = 80L, // Window slide hop size in ms
) {
    val windowSamples: Int get() = ((sampleRate.toLong() * inferenceWindowMs) / 1000L).toInt()
    val hopSamples: Int get() = ((sampleRate.toLong() * hopSizeMs) / 1000L).toInt()
}
