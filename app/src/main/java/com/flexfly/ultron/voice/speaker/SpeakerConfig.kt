package com.flexfly.ultron.voice.speaker

/**
 * Immutable configuration for ECAPA-TDNN Speaker Verification.
 *
 * All parameters are configurable to prevent hardcoded magic numbers.
 */
data class SpeakerConfig(
    // Must be the full ECAPA-TDNN export (assets/ecapa.onnx, ~24MB, 80-bin log-mel input
    // → 192-dim output). ecapa_tdnn.onnx is a toy stub from export_ecapa.py — an
    // untrained Conv1d+Linear whose weights were never trained; it cannot accept the
    // [1, numFrames, 80] log-mel tensor this pipeline feeds, so inference fails and
    // verification rejects every enrolled speaker with zero-vector embeddings.
    val modelPath: String = "ecapa.onnx",
    val embeddingSize: Int = 192, // ECAPA-TDNN output vector dimensionality
    val similarityThreshold: Float = 0.35f, // Cosine similarity threshold for owner authentication
    // Matches the documented UX ("Speak 'Ultron' continuously 3 times") in SettingsScreen.
    val enrollmentSampleCount: Int = 3, // Number of utterances required for enrollment
    val sampleRate: Int = 16000,
)
