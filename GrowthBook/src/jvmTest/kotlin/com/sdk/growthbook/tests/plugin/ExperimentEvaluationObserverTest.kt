package com.sdk.growthbook.tests.plugin

import com.sdk.growthbook.GBSDKBuilder
import com.sdk.growthbook.GrowthBookSDK
import com.sdk.growthbook.model.GBBoolean
import com.sdk.growthbook.model.GBExperiment
import com.sdk.growthbook.model.GBExperimentResult
import com.sdk.growthbook.model.GBFeature
import com.sdk.growthbook.model.GBFeatureRule
import com.sdk.growthbook.model.GBNumber
import com.sdk.growthbook.model.GBString
import com.sdk.growthbook.model.GBValue
import com.sdk.growthbook.plugin.tracking.GrowthBookExperimentObserver
import com.sdk.growthbook.plugin.tracking.GrowthBookPlugin
import com.sdk.growthbook.sandbox.GBCachingLayer
import com.sdk.growthbook.tests.MockNetworkClient
import com.sdk.growthbook.utils.GBTrackData
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExperimentEvaluationObserverTest {
    @Test
    fun repeatedEvaluationsReachObserverWhileExistingTrackingStaysDeduplicated() {
        val observer = RecordingObserver()
        var callbackCount = 0
        val sdk = buildSdk(listOf(observer)) { callbackCount++ }
        try {
            repeat(3) { assertTrue(sdk.feature("flag").experimentResult!!.inExperiment) }

            assertEquals(3, observer.assignments.size)
            assertEquals(1, observer.viewedCount)
            assertEquals(1, callbackCount)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun accountChangesAreObservedWithTheirOwnEvaluationAttributes() = runBlocking {
        val observer = RecordingObserver()
        val sdk = buildSdk(listOf(observer))
        try {
            sdk.feature("flag")
            sdk.setAttributesSync(attributes(accountId = 100))
            sdk.feature("flag")
            sdk.setAttributesSync(attributes(accountId = 200))
            sdk.feature("flag")

            assertEquals(listOf(null, GBNumber(100), GBNumber(200)), observer.assignments.map { it.attributes?.get("account_id") })
            assertEquals(1, observer.viewedCount, "the legacy hash identity is still the same install")
            assertTrue(observer.assignments.all { it.attributes?.get("install_id") == GBString("device") })
        } finally {
            sdk.close()
        }
    }

    @Test
    fun phaseChangeIsObservedEvenWhenTheVariantAndFeatureValueStayTheSame() {
        val observer = RecordingObserver()
        val sdk = buildSdk(listOf(observer))
        try {
            sdk.feature("flag")
            sdk.getGBContext().setProvidedFeatures(features(phase = "2"))
            sdk.feature("flag")

            assertEquals(listOf("1", "2"), observer.assignments.map { it.experiment.phase })
            assertEquals(1, observer.viewedCount)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun remoteEvaluatedTracksReachObserverOnEveryRead() {
        val observer = RecordingObserver()
        val sdk = buildSdk(listOf(observer))
        try {
            sdk.getGBContext().setProvidedFeatures(
                mapOf("flag" to GBFeature(rules = listOf(GBFeatureRule(
                    force = GBBoolean(true),
                    tracks = arrayListOf(GBTrackData(
                        experiment = experiment(),
                        result = GBExperimentResult(
                            inExperiment = true,
                            value = GBBoolean(true),
                            variationId = 0,
                            hashAttribute = "install_id",
                            hashValue = "device",
                        ),
                    )),
                )))),
            )

            repeat(2) { assertEquals(GBBoolean(true), sdk.feature("flag").gbValue) }

            assertEquals(2, observer.assignments.size)
            assertEquals(1, observer.viewedCount)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun excludedUsersAndForcedOverridesDoNotProduceAssignments() {
        val observer = RecordingObserver()
        val sdk = buildSdk(listOf(observer))
        try {
            sdk.run(experiment().copy(coverage = 0.0))
            sdk.setForcedFeatures(mapOf("flag" to GBBoolean(true)))
            sdk.feature("flag")

            assertTrue(observer.assignments.isEmpty())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun throwingObserverCannotPreventAnotherObserverOrLegacyTracking() {
        val failingObserver = object : GrowthBookPlugin, GrowthBookExperimentObserver {
            override fun onExperimentEvaluated(
                experiment: GBExperiment,
                result: GBExperimentResult,
                attributes: Map<String, GBValue>?,
            ) = error("consumer failure")
        }
        val observer = RecordingObserver()
        var callbackCount = 0
        val sdk = buildSdk(listOf(failingObserver, observer)) { callbackCount++ }
        try {
            assertEquals(GBBoolean(true), sdk.feature("flag").gbValue)

            assertEquals(1, observer.assignments.size)
            assertEquals(1, observer.viewedCount)
            assertEquals(1, callbackCount)
        } finally {
            sdk.close()
        }
    }

    private fun buildSdk(plugins: List<GrowthBookPlugin>, onViewed: () -> Unit = {}): GrowthBookSDK =
        GBSDKBuilder(
            apiKey = "observer-test",
            apiHost = "https://example.invalid",
            attributes = attributes(),
            trackingCallback = { _, _ -> onViewed() },
            networkDispatcher = MockNetworkClient(null, null),
            cachingEnabled = false,
        )
            .setCachingLayer(object : GBCachingLayer {
                override fun getContent(fileName: String): String? = null
                override fun saveContent(fileName: String, content: String) = Unit
            })
            .setInitialFeatures(features())
            .setPlugins(plugins)
            .initialize()

    private fun attributes(accountId: Int? = null): Map<String, GBValue> = buildMap {
        put("install_id", GBString("device"))
        accountId?.let { put("account_id", GBNumber(it)) }
    }

    private fun experiment() = GBExperiment(
        key = "experiment",
        variations = listOf(GBBoolean(true), GBBoolean(false)),
        weights = listOf(1.0, 0.0),
        hashAttribute = "install_id",
    )

    private fun features(phase: String = "1") = mapOf(
        "flag" to GBFeature(
            defaultValue = GBBoolean(false),
            rules = listOf(GBFeatureRule(
                key = "experiment",
                variations = experiment().variations,
                weights = experiment().weights,
                hashAttribute = "install_id",
                phase = phase,
            )),
        ),
    )

    private data class Assignment(
        val experiment: GBExperiment,
        val attributes: Map<String, GBValue>?,
    )

    private class RecordingObserver : GrowthBookPlugin, GrowthBookExperimentObserver {
        val assignments = mutableListOf<Assignment>()
        var viewedCount = 0

        override fun onExperimentEvaluated(
            experiment: GBExperiment,
            result: GBExperimentResult,
            attributes: Map<String, GBValue>?,
        ) {
            assignments.add(Assignment(experiment, attributes))
        }

        override fun onExperimentViewed(
            experiment: GBExperiment,
            result: GBExperimentResult,
            attributes: Map<String, GBValue>?,
        ) {
            viewedCount++
        }
    }
}
