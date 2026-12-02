package com.sdk.growthbook.plugin.tracking

import com.sdk.growthbook.model.GBExperiment
import com.sdk.growthbook.model.GBExperimentResult
import com.sdk.growthbook.model.GBValue

/**
 * Observes experiment assignments before the SDK's exposure de-duplication.
 *
 * Register this plugin with [com.sdk.growthbook.GBSDKBuilder.setPlugins]. Unlike
 * [GrowthBookPlugin.onExperimentViewed], this callback runs on every participating evaluation,
 * including remote-evaluated tracks. Consumers can own exposure de-duplication when their identity
 * or experiment phase is more specific than the SDK's hash/experiment/variation key.
 *
 * [attributes] belongs to the same evaluation as [result]. Capture the identity and enqueue work
 * here instead of reading mutable user state in a background task. Implementations must be
 * thread-safe and return quickly. Delivery retries belong to the consumer's queue; another
 * evaluation is not a delivery acknowledgement.
 *
 * This hook does not emit a built-in tracking event or change the existing callback's semantics.
 */
interface GrowthBookExperimentObserver {
    fun onExperimentEvaluated(
        experiment: GBExperiment,
        result: GBExperimentResult,
        attributes: Map<String, GBValue>?,
    )
}
