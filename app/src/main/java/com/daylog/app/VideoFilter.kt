package com.daylog.app

/**
 * Curated real-time color grading presets applied on the GPU via [ColorGradeProcessor].
 * The same grade runs on both the live CameraX preview and the recorded `.mp4` stream.
 */
enum class VideoFilter(
    val key: String,
    val displayName: String,
    val shaderId: Int,
    val swatchColorHex: String
) {
    ORIGINAL("original", "Original", 0, "#8E8E93"),
    CINEMA("cinema", "Cinema", 1, "#2A9D8F"),
    WARM("warm", "Warm", 2, "#F4A261"),
    COOL("cool", "Cool", 3, "#4A90D9"),
    VIVID("vivid", "Vivid", 4, "#E76F51"),
    VINTAGE("vintage", "Vintage", 5, "#C8A97E"),
    MOODY("moody", "Moody", 6, "#5C677D"),
    BW("bw", "B&W", 7, "#D1D1D6");

    companion object {
        fun fromKey(key: String?): VideoFilter {
            return entries.firstOrNull { it.key == key } ?: ORIGINAL
        }
    }
}
