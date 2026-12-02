package com.sdk.growthbook.tests

import com.sdk.growthbook.GBSDKBuilder
import com.sdk.growthbook.features.NETWORK_ROUND_TIMEOUT_MILLIS
import com.sdk.growthbook.model.GBString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SuspendFeatureInitialFetchTests {

    @Test
    fun returnsTheInitialResponseWithoutWaitingForTheOldPollingDelay() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            val read = async { sdk.suspendFeature("flag") }
            runCurrent()
            advanceTimeBy(300)
            network.gets.single().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(read.isCompleted)
            assertTrue(read.await().on)
            assertEquals(300L, testScheduler.currentTime)
            assertEquals(1, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun concurrentReadersWaitForASlowInitialResponseWithoutStartingAnotherGet() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            val reads = List(3) { async { sdk.suspendFeature("flag") } }
            runCurrent()
            advanceTimeBy(1_500)
            runCurrent()

            assertTrue(reads.none { it.isCompleted })
            assertEquals(1, network.gets.size)

            network.gets.single().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(reads.all { it.await().on })
            assertEquals(1, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun readsAnAlreadyAppliedInitialResponseWithoutAnotherGet() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            runCurrent()
            network.gets.single().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(sdk.suspendFeature("flag").on)
            assertEquals(1, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun failedInitialResponseStartsOneRetrySharedByAllReaders() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            val reads = List(3) { async { sdk.suspendFeature("flag") } }
            runCurrent()
            network.gets.single().onError(IllegalStateException("offline"))
            runCurrent()

            assertEquals(2, network.gets.size)
            assertTrue(reads.none { it.isCompleted })

            network.gets.last().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(reads.all { it.await().on })
            assertEquals(2, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun initialRequestWithoutACallbackTimesOutBeforeRetrying() = runTest {
        val network = PendingNetworkClient()
        val refreshResults = mutableListOf<Boolean>()
        val sdk = builder(network)
            .setCoroutineContext(StandardTestDispatcher(testScheduler))
            .setRefreshHandler { success, _ -> refreshResults.add(success) }
            .initialize()
        try {
            val reads = List(3) { async { sdk.suspendFeature("flag") } }
            runCurrent()
            advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS - 1)
            runCurrent()
            assertEquals(1, network.gets.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, network.gets.size)
            assertEquals(listOf(false), refreshResults)

            network.gets.last().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(reads.all { it.await().on })
            assertEquals(listOf(false, true), refreshResults)
            assertEquals(2, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun dispatcherThatNeverCallsBackExhaustsBoundedRetries() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            val read = async { sdk.suspendFeature("flag") }
            advanceUntilIdle()

            assertTrue(read.isCompleted)
            assertFalse(read.await().on)
            assertEquals(6, network.gets.size, "One initial request and five bounded retries")
            assertEquals(211_000L, testScheduler.currentTime)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun cancellingOneInitialReaderDoesNotCancelTheSharedRequest() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        try {
            val cancelledRead = async { sdk.suspendFeature("flag") }
            val survivingRead = async { sdk.suspendFeature("flag") }
            runCurrent()
            cancelledRead.cancelAndJoin()

            assertTrue(cancelledRead.isCancelled)
            assertFalse(survivingRead.isCompleted)
            assertEquals(1, network.gets.size)

            network.gets.single().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(survivingRead.await().on)
            assertEquals(1, network.gets.size)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun closingSdkCancelsAnAlreadyWaitingInitialReader() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network).setCoroutineContext(StandardTestDispatcher(testScheduler)).initialize()
        val read = async { sdk.suspendFeature("flag") }
        runCurrent()
        assertFalse(read.isCompleted)

        sdk.close()
        runCurrent()

        assertTrue(read.isCancelled)
        assertEquals(0L, testScheduler.currentTime, "Closing must cancel without waiting for the timeout")
        assertEquals(1, network.gets.size)
    }

    @Test
    fun initialRemoteEvalReaderWaitsForTheLatestAttributeGeneration() = runTest {
        val network = PendingNetworkClient()
        val sdk = builder(network, remoteEval = true)
            .setCoroutineContext(StandardTestDispatcher(testScheduler))
            .initialize()
        try {
            val read = async { sdk.suspendFeature("flag") }
            runCurrent()
            sdk.setAttributes(mapOf("id" to GBString("next-user")))
            runCurrent()
            advanceTimeBy(1_500)
            runCurrent()

            assertEquals(2, network.posts.size)
            assertTrue(network.gets.isEmpty())
            network.posts.first().onSuccess(DISABLED_FLAG_PAYLOAD)
            runCurrent()
            assertFalse(read.isCompleted, "A superseded response cannot complete the initial read")

            network.posts.last().onSuccess(ENABLED_FLAG_PAYLOAD)
            runCurrent()

            assertTrue(read.await().on)
            assertEquals(2, network.posts.size)
            assertTrue(network.gets.isEmpty())
        } finally {
            sdk.close()
        }
    }

    private fun builder(network: PendingNetworkClient, remoteEval: Boolean = false) = GBSDKBuilder(
        apiKey = "suspend-initial-fetch-test",
        apiHost = "https://cdn.growthbook.io",
        attributes = mapOf("id" to GBString("first-user")),
        networkDispatcher = network,
        trackingCallback = { _, _ -> },
        cachingEnabled = false,
        remoteEval = remoteEval,
    ).setCachingLayer(FakeCachingLayer())

    private class PendingNetworkClient : MockNetworkClient(null, null) {
        val gets = mutableListOf<PendingRequest>()
        val posts = mutableListOf<PendingRequest>()

        override fun consumeGETRequestWithNotModified(
            request: String,
            onSuccess: (String) -> Unit,
            onError: (Throwable) -> Unit,
            onNotModified: () -> Unit,
        ): Job {
            gets.add(PendingRequest(onSuccess, onError))
            return Job().apply { complete() }
        }

        override fun consumePOSTRequest(
            url: String,
            bodyParams: Map<String, Any>,
            onSuccess: (String) -> Unit,
            onError: (Throwable) -> Unit,
        ) {
            posts.add(PendingRequest(onSuccess, onError))
        }
    }

    private data class PendingRequest(val onSuccess: (String) -> Unit, val onError: (Throwable) -> Unit)

    private companion object {
        const val ENABLED_FLAG_PAYLOAD = """{"features":{"flag":{"defaultValue":true}}}"""
        const val DISABLED_FLAG_PAYLOAD = """{"features":{"flag":{"defaultValue":false}}}"""
    }
}
