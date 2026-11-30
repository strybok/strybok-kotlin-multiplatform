package com.strybok.kmp

import com.strybok.kmp.internal.NSUrlSessionTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSURL
import platform.Foundation.NSUserActivity
import platform.Foundation.NSUserActivityTypeBrowsingWeb

@OptIn(ExperimentalCoroutinesApi::class)
class StrybokIosTest {
    @Test
    fun handleUrlForwardsOurLinksAndRejectsOthers() = runTest {
        val api = FakeApi()
        val sdk = sdk(api, source = PushLinkSource())
        val received = collectLinks(sdk)
        sdk.start()

        assertTrue(sdk.handleUrl(NSURL(string = "$INVITE?token=secret")))
        assertFalse(sdk.handleUrl(NSURL(string = "https://evil.example.com/invite777")))
        assertFalse(sdk.handleUrl(NSURL(string = "myapp://open")))
        advanceUntilIdle()

        assertEquals(listOf("$INVITE?token=secret"), received.map { it.url })
        assertEquals(1, api.resolves.size)
        sdk.dispose()
    }

    @Test
    fun handleUserActivityTakesUniversalLinksOnly() = runTest {
        val api = FakeApi()
        val sdk = sdk(api, source = PushLinkSource())
        val received = collectLinks(sdk)
        sdk.start()

        val web = NSUserActivity(activityType = NSUserActivityTypeBrowsingWeb)
        web.webpageURL = NSURL(string = INVITE)
        assertTrue(sdk.handleUserActivity(web))

        val empty = NSUserActivity(activityType = NSUserActivityTypeBrowsingWeb)
        assertFalse(sdk.handleUserActivity(empty))

        val other = NSUserActivity(activityType = "com.example.handoff")
        assertFalse(sdk.handleUserActivity(other))
        advanceUntilIdle()

        assertEquals(listOf(INVITE), received.map { it.url })
        sdk.dispose()
    }

    @Test
    fun handleUrlTakesPathLinksAndLongLinksOnlyWithTheOption() = runTest {
        val path = "https://$HOST/product/42?id=7&secret=x"
        val long = "https://$HOST/?link=https%3A%2F%2Fexample.com%2Fp%3Fid%3D7&apn=com.example.app"

        val without = sdk(FakeApi(), source = PushLinkSource())
        assertFalse(without.handleUrl(NSURL(string = path)))
        assertFalse(without.handleUrl(NSURL(string = long)))
        without.dispose()

        val api = FakeApi()
        val sdk = sdk(api, source = PushLinkSource(), parameterLinks = ParameterLinks(listOf("id")))
        val received = collectLinks(sdk)
        sdk.start()
        assertTrue(sdk.handleUrl(NSURL(string = path)))
        val web = NSUserActivity(activityType = NSUserActivityTypeBrowsingWeb)
        web.webpageURL = NSURL(string = long)
        assertTrue(sdk.handleUserActivity(web))
        advanceUntilIdle()

        assertEquals(listOf(path, long), received.map { it.url })
        val lookups = listOf(
            "https://$HOST/product/42?id=7",
            "https://$HOST/?link=https%3A%2F%2Fexample.com%2Fp%3Fid%3D7&apn=com.example.app",
        )
        assertEquals(lookups, api.resolves.map { it.lookup })
        lookups.zip(api.resolves).forEach { (lookup, request) -> assertResolveRequest(lookup, request) }
        sdk.dispose()
    }

    /** No HTTP server is available here, so only the failure path of NSURLSession is exercised. */
    @Test
    fun theNsUrlSessionTransportReportsARefusedConnectionAsAnException() = runTest {
        val error = assertFailsWith<Exception> {
            NSUrlSessionTransport.execute(
                HttpRequest(
                    "POST",
                    "https://127.0.0.1:1/v1/public/resolve",
                    mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                    """{"url":"$INVITE"}""",
                    5.seconds,
                ),
            )
        }
        assertFalse(error is HttpTimeoutException, "$error")
    }
}
