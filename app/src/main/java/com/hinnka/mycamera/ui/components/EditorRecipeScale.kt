package com.hinnka.mycamera.ui.components

import com.hinnka.mycamera.model.RecipeParam

// The editor's rulers keep the -10..10 / 0..10 display scale (fractions allowed); the recipe panel uses whole steps.

/** 曝光参数常见 1/3 EV 档位列表 */
internal val exposureSteps = listOf(
    -2.0f, -1.7f, -1.3f, -1.0f, -0.7f, -0.3f,
    0.0f,
    0.3f, 0.7f, 1.0f, 1.3f, 1.7f, 2.0f
)

internal fun RecipeParam.displayValueRange(): ClosedFloatingPointRange<Float> = when {
    this == RecipeParam.EXPOSURE -> minValue..maxValue
    usesSignedDisplayScale() -> -10f..10f
    else -> 0f..10f
}

internal fun RecipeParam.toDisplayValue(rawValue: Float): Float {
    val value = clamp(rawValue)
    if (this == RecipeParam.EXPOSURE) return value
    if (!usesSignedDisplayScale()) {
        val span = (maxValue - minValue).coerceAtLeast(0.0001f)
        return ((value - minValue) / span * 10f).coerceIn(0f, 10f)
    }
    return if (value >= defaultValue) {
        val positiveSpan = (maxValue - defaultValue).coerceAtLeast(0.0001f)
        ((value - defaultValue) / positiveSpan * 10f).coerceIn(0f, 10f)
    } else {
        val negativeSpan = (defaultValue - minValue).coerceAtLeast(0.0001f)
        ((value - defaultValue) / negativeSpan * 10f).coerceIn(-10f, 0f)
    }
}

internal fun RecipeParam.fromDisplayValue(displayValue: Float): Float {
    if (this == RecipeParam.EXPOSURE) return clamp(displayValue)
    if (!usesSignedDisplayScale()) {
        val fraction = (displayValue / 10f).coerceIn(0f, 1f)
        return clamp(minValue + (maxValue - minValue) * fraction)
    }
    val normalized = (displayValue / 10f).coerceIn(-1f, 1f)
    val raw = if (normalized >= 0f) {
        defaultValue + normalized * (maxValue - defaultValue)
    } else {
        defaultValue + normalized * (defaultValue - minValue)
    }
    return clamp(raw)
}
