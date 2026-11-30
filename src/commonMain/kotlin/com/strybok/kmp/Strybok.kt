package com.strybok.kmp

import com.strybok.kmp.internal.appOpenEventBody
import com.strybok.kmp.internal.AttestationApi
import com.strybok.kmp.internal.AttestationSession
import com.strybok.kmp.internal.Attestor
import com.strybok.kmp.internal.DeferredLinks
import com.strybok.kmp.internal.DeferredSetup
import com.strybok.kmp.internal.DisposedException
import com.strybok.kmp.internal.KEY_REFUSED_MESSAGE
import com.strybok.kmp.internal.NotJsonException
import com.strybok.kmp.internal.asciiLowercase
import com.strybok.kmp.internal.createLinkBody
import com.strybok.kmp.internal.deferredNeedsContext
import com.strybok.kmp.internal.deferredSetup
import com.strybok.kmp.internal.keyInUsePause
import com.strybok.kmp.internal.newIdempotencyKey
import com.strybok.kmp.internal.normalizeApiBaseUrl
import com.strybok.kmp.internal.parseCreateLinkResponse
import com.strybok.kmp.internal.parseAttestationError
import com.strybok.kmp.internal.parseLinkUrl
import com.strybok.kmp.internal.parseResolveResponse
import com.strybok.kmp.internal.parseRetryAfterSeconds
import com.strybok.kmp.internal.parseValidationError
import com.strybok.kmp.internal.platformAttestor
import com.strybok.kmp.internal.platformCoroutineContext
import com.strybok.kmp.internal.platformHttpTransport
import com.strybok.kmp.internal.platformName
import com.strybok.kmp.internal.resolveBody
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Version reported with analytics events. */
public const val STRYBOK_SDK_VERSION: String = "0.7.0"

/** Returned by [Strybok.addListener]; call [cancel] to stop receiving links. */
public fun interface Subscription {
    public fun cancel()
}

/**
 * Entry point of the SDK.
 *
 * ```kotlin
 * val strybok = Strybok(
 *     apiBaseUrl = "https://api.strybok.com",
 *     allowedHosts = setOf("my-app.strybok.link"),
 * )
 * scope.launch { strybok.links.collect { link -> navigate(link.routePath) } }
 * scope.launch { strybok.start() }
 * ```
 *
 * Every resolved link is delivered exactly once. [createLink] makes a link to share; it needs
 * a `clientKey` and is independent of incoming links. The class is thread-safe.
 *
 * Restoring a link after the app was installed ("deferred links") is optional and off by
 * default; see the `deferredLinks` argument, [enableDeferredLinks] and, on iOS,
 * [redeemPastedLink].
 */
public class Strybok internal constructor(
    apiBaseUrl: String,
    allowedHosts: Set<String>,
    /** Time allowed for one attempt of a resolve or create-link request. */
    public val timeout: Duration,
    /**
     * Extra attempts after a timeout, network error or 5xx, and for [createLink] after a
     * `409 IDEMPOTENCY_KEY_IN_USE`. Other 4xx answers are never retried.
     */
    public val maxRetries: Int,
    /** Pause before the first retry; doubles for each further retry. */
    public val retryDelay: Duration,
    /** The identical URL received again within this window is dropped as a duplicate. */
    public val dedupeWindow: Duration,
    /** Whether a best-effort `app_open` event is sent after a link was resolved. */
    public val reportAppOpens: Boolean,
    private val onError: ((StrybokException) -> Unit)?,
    private val linkSource: LinkSource,
    private val transport: HttpTransport,
    coroutineContext: CoroutineContext,
    private val timeSource: TimeSource.WithComparableMarks,
    clientKey: String?,
    /** How `createLink` proves it comes from a genuine app; `null` when it does not (the default). */
    private val attestor: Attestor? = null,
    /** Wall clock; only compared with the expiry of an attestation token. */
    private val wallClock: () -> Instant = { Clock.System.now() },
    /** Deferred links: off, and without a platform, unless the public constructor says otherwise. */
    deferred: DeferredSetup = DeferredSetup(),
    /**
     * Links without an API call (path links and Firebase long links), off when `null`: see
     * [ParameterLinks]. Without it only single-slug links are ours when they are tapped, and
     * resolving sends exactly what 0.4.0 sent. A deferred link — restored from the install
     * referrer or pasted — may be a path link or a long link either way (decision 0045).
     */
    public val parameterLinks: ParameterLinks? = null,
) {
    /**
     * @param apiBaseUrl base URL of the API, e.g. `https://api.strybok.com`; a path prefix is kept.
     * @param allowedHosts link hostnames of this app; links on any other host are ignored.
     * @param onError receives errors for links of this app that could not be resolved. Links
     *   that are simply not ours are ignored without an error.
     * @param linkSource where URLs come from; the default is fed by [handleLink] and the
     *   platform glue built on it.
     * @param transport performs the HTTP calls; replace it in tests.
     * @param coroutineContext where the SDK works and where [onError] and listeners are called;
     *   the main thread on Android and iOS by default.
     * @param clientKey publishable key of the application (`pk_…`), shown in the dashboard under
     *   "Links from the app". Only needed for [createLink]. It is safe to ship inside the app:
     *   it can only create links for the route patterns the owner listed. Never put a secret
     *   API key (`lb_…`) here.
     * @param attestation extra protection for [createLink], off by default: prove to the service
     *   that the request comes from a genuine build of the app on a genuine device — Apple App
     *   Attest on iOS, Google Play Integrity on Android (which also needs
     *   [integrityTokenProvider]). The JVM target cannot attest. Needs [clientKey]. The proof is
     *   made lazily inside `createLink`, never when the SDK starts or a link arrives. See
     *   `docs/link-creation-security.md` for what it does and does not protect.
     * @param integrityTokenProvider Android only: where the Play Integrity token comes from when
     *   [attestation] is on, usually a `PlayIntegrityTokenProvider`. `null` — for example in a
     *   build for a market without Google Play — means the Android app cannot attest: links are
     *   requested without a proof and the service decides. Ignored on iOS and the JVM.
     * @param deferredLinks restore a link that was tapped before the app was installed, off by
     *   default. **Android:** on the first launch the SDK asks [installReferrerSources] for the
     *   store's install referrer and, when it carries a click id of the service, delivers that
     *   link like any other; needs [platformContext]. **iOS:** enables [redeemPastedLink] — the
     *   SDK itself does nothing until the app hands over a string the person pasted — and, only
     *   together with [allowProbabilisticMatching], the automatic guess. Ignored on the JVM.
     *   The link may be a stored link, a path link or a Firebase long link, with or without
     *   [parameterLinks]. With `false` nothing is read, sent or stored. Reading a referrer is
     *   access to information stored on the device: if the app asks for consent first, leave
     *   this `false` and call [enableDeferredLinks] afterwards.
     * @param installReferrerSources Android only: the stores to ask when [deferredLinks] is on,
     *   in this order, e.g. `listOf(PlayInstallReferrerSource(context))`. Empty means the check
     *   ends at once with [DeferredLinkStatus.UNAVAILABLE].
     * @param allowProbabilisticMatching iOS only, and only together with [deferredLinks]: on the
     *   first launch let the service **guess** which link the person tapped, from the network
     *   address of the device, its family (iPhone, iPad, iPod) and its first language. **This
     *   is fingerprinting in Apple's terms: the App Store Review Guidelines and the Apple
     *   Developer Program License Agreement forbid deriving data from a device to identify it,
     *   with or without the user's consent.** A match is a guess and can be another person's
     *   link — see [ResolvedDeepLink.isProbabilisticMatch]. Off by default; not recommended.
     * @param platformContext Android only: the application `Context`, needed when
     *   [deferredLinks] is (or will be) switched on. `null` on iOS and the JVM.
     * @param parameterLinks links without an API call, off by default: also deliver path links
     *   (`https://my-app.strybok.link/product/42?id=7`) and Firebase long links
     *   (`https://my-app.strybok.link/?link=…`), and send the values of these payload keys with
     *   them. Copy `parameterLinks.payloadKeys` of the integration guide, e.g.
     *   `ParameterLinks(listOf("id", "lang"))`; see [ParameterLinks]. Without it only single-slug
     *   links are ours when they are tapped, and resolving sends exactly what 0.4.0 sent.
     *   Deferred links follow the rules of this option either way.
     * @throws IllegalArgumentException when a value is out of range, or when [deferredLinks] is
     *   on for Android without a [platformContext]. ([ParameterLinks] checks its keys itself, in
     *   the same way.)
     */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        timeout: Duration = 5.seconds,
        maxRetries: Int = 2,
        retryDelay: Duration = 400.milliseconds,
        dedupeWindow: Duration = 2.seconds,
        reportAppOpens: Boolean = true,
        onError: ((StrybokException) -> Unit)? = null,
        linkSource: LinkSource = PushLinkSource(),
        transport: HttpTransport = platformHttpTransport(),
        coroutineContext: CoroutineContext = platformCoroutineContext(),
        clientKey: String? = null,
        attestation: Boolean = false,
        integrityTokenProvider: IntegrityTokenProvider? = null,
        deferredLinks: Boolean = false,
        installReferrerSources: List<InstallReferrerSource> = emptyList(),
        allowProbabilisticMatching: Boolean = false,
        platformContext: PlatformContext? = null,
        parameterLinks: ParameterLinks? = null,
    ) : this(
        apiBaseUrl, allowedHosts, timeout, maxRetries, retryDelay, dedupeWindow, reportAppOpens,
        onError, linkSource, transport, coroutineContext, TimeSource.Monotonic, clientKey,
        if (attestation) platformAttestor(integrityTokenProvider) else null,
        deferred = deferredSetup(deferredLinks, installReferrerSources, allowProbabilisticMatching, platformContext),
        parameterLinks = parameterLinks,
    )

    /** All defaults; convenient from Swift, where Kotlin default arguments are not available. */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        onError: ((StrybokException) -> Unit)?,
    ) : this(apiBaseUrl, allowedHosts, timeout = 5.seconds, onError = onError)

    /** All defaults plus the [clientKey] for [createLink]; convenient from Swift. */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        clientKey: String?,
        onError: ((StrybokException) -> Unit)?,
    ) : this(apiBaseUrl, allowedHosts, timeout = 5.seconds, onError = onError, clientKey = clientKey)

    /**
     * All defaults plus the [clientKey] and the [attestation] switch for [createLink];
     * convenient from Swift, where App Attest needs nothing else.
     */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        clientKey: String?,
        attestation: Boolean,
        onError: ((StrybokException) -> Unit)?,
    ) : this(
        apiBaseUrl, allowedHosts, timeout = 5.seconds, onError = onError, clientKey = clientKey,
        attestation = attestation,
    )

    /**
     * All defaults plus the switches of [createLink] and of deferred links; convenient from
     * Swift. [allowProbabilisticMatching] is forbidden by Apple's rules — read the constructor
     * with all arguments before passing `true`.
     */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        clientKey: String?,
        attestation: Boolean,
        deferredLinks: Boolean,
        allowProbabilisticMatching: Boolean,
        onError: ((StrybokException) -> Unit)?,
    ) : this(
        apiBaseUrl, allowedHosts, timeout = 5.seconds, onError = onError, clientKey = clientKey,
        attestation = attestation, deferredLinks = deferredLinks,
        allowProbabilisticMatching = allowProbabilisticMatching,
    )

    /**
     * All defaults plus the switches of [createLink], of deferred links and of links without an
     * API call ([parameterLinks]); convenient from Swift. [allowProbabilisticMatching] is
     * forbidden by Apple's rules — read the constructor with all arguments before passing `true`.
     */
    public constructor(
        apiBaseUrl: String,
        allowedHosts: Set<String>,
        clientKey: String?,
        attestation: Boolean,
        deferredLinks: Boolean,
        allowProbabilisticMatching: Boolean,
        parameterLinks: ParameterLinks?,
        onError: ((StrybokException) -> Unit)?,
    ) : this(
        apiBaseUrl, allowedHosts, timeout = 5.seconds, onError = onError, clientKey = clientKey,
        attestation = attestation, deferredLinks = deferredLinks,
        allowProbabilisticMatching = allowProbabilisticMatching, parameterLinks = parameterLinks,
    )

    init {
        require(maxRetries >= 0) { "maxRetries must not be negative" }
        require(timeout.isPositive()) { "timeout must be positive" }
        require(!retryDelay.isNegative()) { "retryDelay must not be negative" }
    }

    /** Base URL of the Strybok API, without a trailing slash. */
    public val apiBaseUrl: String = normalizeApiBaseUrl(apiBaseUrl)

    /** Link hostnames of this app, lower-case. */
    public val allowedHosts: Set<String> = allowedHosts.mapTo(mutableSetOf()) { it.asciiLowercase() }

    /** The publishable key without surrounding whitespace; `null` when none was given. */
    private val clientKey: String? = clientKey?.trim()?.takeIf { it.isNotEmpty() }

    private class State(
        val subscribers: List<Channel<ResolvedDeepLink>> = emptyList(),
        /** Links resolved while nobody was listening (typically the cold-start link). */
        val pending: List<ResolvedDeepLink> = emptyList(),
        /** The launch link while it is still in [pending]. */
        val initial: ResolvedDeepLink? = null,
        val disposed: Boolean = false,
    )

    private class Seen(val url: String, val at: ComparableTimeMark)

    private val scope = CoroutineScope(SupervisorJob() + coroutineContext)
    private val state = AtomicReference(State())
    private val lastSeen = AtomicReference<Seen?>(null)

    /** Created by the first [createLink] that needs it; never by [start] or an incoming link. */
    private val attestation = AtomicReference<AttestationSession?>(null)

    /** Whether a link of this app was accepted since the process started; a deferred link then loses. */
    private val normalLinkAccepted = AtomicBoolean(false)

    private val deferredLinks = DeferredLinks(
        setup = deferred,
        scope = scope,
        allowedHosts = this.allowedHosts,
        sdkVersion = STRYBOK_SDK_VERSION,
        post = ::postDeferred,
        normalLinkAccepted = { normalLinkAccepted.load() },
        // Like any other link, but it is never the launch link and no `app_open` is reported.
        deliver = { link -> deliver(link, isInitial = false) },
    )

    private val startJob: Deferred<Unit> = scope.async(start = CoroutineStart.LAZY) {
        // Listen first so a link arriving during start-up is not missed. Undispatched: the
        // subscription exists before the launch URL is read.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            linkSource.links
                .catch { /* A broken source ends the stream; links already received still work. */ }
                .collect { url -> if (accept(url)) scope.launch { process(url, isInitial = false) } }
        }
        val initial = try {
            linkSource.getInitialLink()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // The platform could not tell us; treat as "no launch link".
        }
        if (initial != null && accept(initial)) process(initial, isInitial = true)
        // Everything `start` does is done; the deferred-link check is a coroutine of its own.
        deferredLinks.onStarted()
    }

    /**
     * Resolved links, each delivered exactly once.
     *
     * Links that arrive while nobody collects (for example the one that cold-started the app)
     * are kept and delivered as soon as a collector attaches. The flow completes on [dispose].
     */
    public val links: Flow<ResolvedDeepLink> = flow {
        val channel = subscribe() ?: return@flow
        try {
            for (link in channel) emit(link)
        } finally {
            unsubscribe(channel)
        }
    }

    /**
     * Callback alternative to [links] (handy from Swift). [listener] is called on the SDK's
     * coroutine context: the main thread on Android and iOS. Queued links are delivered to
     * the first listener, like with [links].
     */
    public fun addListener(listener: (ResolvedDeepLink) -> Unit): Subscription {
        val channel = subscribe() ?: return Subscription { }
        val job = scope.launch { for (link in channel) listener(link) }
        // Not try/finally: a job cancelled before it ran never enters its body.
        job.invokeOnCompletion { unsubscribe(channel) }
        return Subscription { job.cancel() }
    }

    /**
     * Starts listening for links and handles the one that launched the app.
     *
     * Returns once the launch link, if any, has been resolved (or has failed), so it is safe
     * to wait for it before building the navigation graph. Calling it again is harmless.
     *
     * @throws IllegalStateException after [dispose].
     */
    @Throws(IllegalStateException::class, CancellationException::class)
    public suspend fun start() {
        checkNotDisposed()
        try {
            startJob.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // The caller was cancelled: propagate.
            // Otherwise the SDK was disposed while starting: nothing left to wait for.
        }
    }

    /**
     * The link that launched the app, if it has not been delivered through [links] or a
     * listener yet. Returns it at most once and removes it from the queue, so using both APIs
     * never navigates twice. Starts the SDK if needed.
     *
     * @throws IllegalStateException after [dispose].
     */
    @Throws(IllegalStateException::class, CancellationException::class)
    public suspend fun getInitialLink(): ResolvedDeepLink? {
        start()
        while (true) {
            val current = state.load()
            val initial = current.initial ?: return null
            val next = State(
                subscribers = current.subscribers,
                pending = current.pending.filter { it !== initial },
                initial = null,
                disposed = current.disposed,
            )
            if (state.compareAndSet(current, next)) {
                return initial.takeIf { next.pending.size < current.pending.size }
            }
        }
    }

    /**
     * Whether [url] is a Strybok link of this app: `https`, a host from [allowedHosts], no
     * credentials, default port and a single slug path — or, with [parameterLinks], a route path
     * or a Firebase long link.
     */
    public fun isStrybokLink(url: String): Boolean = parseLinkUrl(url, allowedHosts, parameterLinks) != null

    /**
     * Hands a URL received from the OS to the SDK. The platform glue (`handleIntent` on
     * Android, `handleUrl` / `handleUserActivity` on iOS) calls this for you. A URL handed
     * over before [start] is the launch link.
     *
     * @return `true` when the URL is a link of this app and was accepted; `false` when it is
     *   not ours (handle it yourself) or the SDK was disposed.
     * @throws IllegalStateException when a custom [LinkSource] was configured.
     */
    public fun handleLink(url: String): Boolean {
        val source = linkSource as? PushLinkSource
            ?: throw IllegalStateException("handleLink needs the default PushLinkSource")
        if (state.load().disposed || !isStrybokLink(url)) return false
        source.push(url)
        return true
    }

    /**
     * Resolves [url] through the API without touching [links] and without reporting an app
     * open (QR scanners, tests).
     *
     * @throws StrybokException [UnsupportedLinkException] before any network call when the URL
     *   is not ours, [LinkNotFoundException] for unknown, disabled or expired links, and
     *   network / timeout / server errors otherwise.
     * @throws IllegalStateException after [dispose].
     */
    @Throws(StrybokException::class, IllegalStateException::class, CancellationException::class)
    public suspend fun resolve(url: String): ResolvedDeepLink {
        checkNotDisposed()
        val link = parseLinkUrl(url, allowedHosts, parameterLinks)
            ?: throw UnsupportedLinkException("Not a link for this app", url)
        val request = HttpRequest(
            method = "POST",
            url = "$apiBaseUrl/v1/public/resolve",
            headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            // Of the query only the campaign parameters (and the configured payload keys) are
            // sent; the rest and the fragment may hold private data. The lookup goes in the body,
            // never into the request URL: URLs end up in proxy and platform logs, and a link can
            // carry a secret in its path. Every attempt sends this body.
            body = resolveBody(link.lookup),
            timeout = timeout,
        )
        return send(request, url, "The resolve request timed out") { response ->
            when (val status = response.statusCode) {
                200 -> parseResolveResponse(url, response.body)
                    ?: throw StrybokServerException("Malformed resolve response", url, 200)
                404 -> throw LinkNotFoundException(url)
                // Client errors will not improve.
                else -> throw StrybokServerException("Unexpected status $status", url, status)
            }
        }
    }

    /**
     * Asks the service for a short link to a screen of this app — the "Share" button.
     *
     * Needs the `clientKey` constructor argument and the "Links from the app" feature enabled
     * for the application in the dashboard, with a route pattern that covers [routePath]. It
     * runs only when you call it, is independent of [start] and of incoming links, and does not
     * use [allowedHosts].
     *
     * Creating is idempotent: the same content always returns the same active link, so
     * timeouts, network errors and 5xx answers are retried like for [resolve], and repeated
     * taps on "Share" do not pile up links. Every attempt of one call sends the same random
     * `Idempotency-Key`, so a retry after a lost answer, or while the first attempt still
     * runs (`409 IDEMPOTENCY_KEY_IN_USE`, retried like a 5xx), gets the link of that attempt.
     * Errors are thrown to the caller and never reach `onError`.
     *
     * Do not put personal data into [routePath] or [payload]: whoever receives the link can
     * read them.
     *
     * With the `attestation` option switched on, the first call (and about one call an hour
     * after that) first proves to the service that it comes from a genuine build of the app. A
     * device that cannot produce the proof still sends the request; the service then decides,
     * and answers with [StrybokAttestationRequiredException] when the owner only accepts
     * attested apps.
     *
     * @param routePath in-app route the link opens; starts with a single `/`, at most 512 characters.
     * @param payload optional JSON object attached to the link. Values may be `String`,
     *   `Boolean`, `Int`, `Long`, finite `Double`s, `null`, `List`s and `Map`s with `String`
     *   keys (a kotlinx.serialization `JsonObject` works too).
     * @param title optional title of the link preview.
     * @param description optional description of the link preview.
     * @param imageUrl optional public HTTPS URL of the link preview image.
     * @throws StrybokException [StrybokUnauthorizedException] when no client key is configured
     *   (before any network call) or the service refuses it, [StrybokValidationException] when
     *   the request is rejected by the SDK or the service, [RouteNotAllowedException],
     *   [StrybokRateLimitedException], [StrybokAttestationRequiredException] /
     *   [StrybokAttestationFailedException] when the owner asks for attestation, and
     *   [StrybokNetworkException] / [StrybokTimeoutException] / [StrybokServerException] after
     *   all retries.
     * @throws IllegalStateException after [dispose].
     */
    @Throws(StrybokException::class, IllegalStateException::class, CancellationException::class)
    public suspend fun createLink(
        routePath: String,
        payload: Map<String, Any?>? = null,
        title: String? = null,
        description: String? = null,
        imageUrl: String? = null,
    ): CreatedLink {
        checkNotDisposed()
        val key = clientKey ?: throw StrybokUnauthorizedException("No clientKey is configured")
        // A real key is plain ASCII. Anything else can only be refused, and must not reach an
        // HTTP header (or an error message of the HTTP stack complaining about it).
        if (!key.all { it in '!'..'~' }) {
            throw StrybokUnauthorizedException("The configured clientKey is not a valid key")
        }
        if (!routePath.startsWith("/") || routePath.startsWith("//") ||
            routePath.length > MAX_ROUTE_PATH_LENGTH
        ) {
            throw preflightFailure(
                "routePath",
                "routePath must start with a single '/' and be at most $MAX_ROUTE_PATH_LENGTH characters long",
            )
        }
        // Built once: every retry sends exactly the same body.
        val body = try {
            createLinkBody(routePath, payload, title, description, imageUrl)
        } catch (e: NotJsonException) {
            throw preflightFailure("payload", e.message.orEmpty())
        }
        // One key for this call and every attempt of it, the request sent again after a new
        // attestation included, never for another call (decision 0037).
        val idempotencyKey = newIdempotencyKey()
        val session = attestor?.let { attestationSession(it, key) }
        // Lazily, here and nowhere else: the first call attests, later ones reuse the token.
        var token = session?.token()
        var response = sendCreateLink(key, token, body, idempotencyKey)
        if (session != null && token != null && response.attestationError()?.first == ATTESTATION_INVALID) {
            // The token expired, is used up or was refused: attest again and repeat the same
            // request, once. This does not count against maxRetries.
            val reason = response.attestationError()?.second
            session.discard(token)
            token = session.token() ?: throw StrybokAttestationFailedException(reason)
            response = sendCreateLink(key, token, body, idempotencyKey)
            // Refused as well: the next call starts with a new attestation.
            if (response.attestationError()?.first == ATTESTATION_INVALID) session.discard(token)
        }
        return when (val status = response.statusCode) {
            200, 201 -> parseCreateLinkResponse(response.body)
                ?: throw StrybokServerException("Malformed create-link response", null, status)
            401 -> {
                val (code, reason) = response.attestationError() ?: (null to null)
                throw when (code) {
                    ATTESTATION_REQUIRED -> StrybokAttestationRequiredException()
                    ATTESTATION_INVALID -> StrybokAttestationFailedException(reason)
                    else -> StrybokUnauthorizedException(KEY_REFUSED_MESSAGE)
                }
            }
            403 -> throw RouteNotAllowedException(routePath)
            429 -> throw StrybokRateLimitedException(parseRetryAfterSeconds(response.header("Retry-After")))
            // 422 IDEMPOTENCY_KEY_REUSED included: one key with two bodies, which only a bug causes.
            400, 413, 422 -> {
                val (message, issues) = parseValidationError(response.body)
                throw StrybokValidationException(
                    message ?: "The service rejected the request (HTTP $status)", issues,
                )
            }
            else -> throw StrybokServerException("Unexpected status $status", null, status)
        }
    }

    /**
     * One create-link request with the usual retries, `409 IDEMPOTENCY_KEY_IN_USE` included;
     * returns the first other answer below 500.
     */
    private suspend fun sendCreateLink(
        key: String,
        token: String?,
        body: String,
        idempotencyKey: String,
    ): HttpResponse {
        val request = HttpRequest(
            method = "POST",
            url = "$apiBaseUrl/v1/public/links",
            headers = buildMap {
                put("Content-Type", "application/json")
                put("Accept", "application/json")
                put("X-Strybok-Key", key)
                put("Idempotency-Key", idempotencyKey)
                if (token != null) put("X-Strybok-Attestation", token)
            },
            body = body,
            timeout = timeout,
        )
        return send(request, null, "The create-link request timed out", retryAnswer = ::keyInUsePause) { it }
    }

    private fun attestationSession(attestor: Attestor, key: String): AttestationSession {
        attestation.load()?.let { return it }
        val created = AttestationSession(
            attestor, AttestationApi(apiBaseUrl, key, timeout, transport), scope, timeSource, wallClock,
        )
        return if (attestation.compareAndSet(null, created)) created else attestation.load() ?: created
    }

    /** `error.code` and `error.details.reason` of a 401 that is about attestation; `null` otherwise. */
    private fun HttpResponse.attestationError(): Pair<String, String?>? {
        if (statusCode != 401) return null
        val (code, reason) = parseAttestationError(body)
        return if (code == ATTESTATION_INVALID || code == ATTESTATION_REQUIRED) code to reason else null
    }

    /** [createLink] with only a route; convenient from Swift, where default arguments are not available. */
    @Throws(StrybokException::class, IllegalStateException::class, CancellationException::class)
    public suspend fun createLink(routePath: String): CreatedLink =
        createLink(routePath, null, null, null, null)

    // --- Deferred links -----------------------------------------------------------------------

    /**
     * Where the deferred-link check stands: `value` is readable at any time and the flow is
     * observable. For developers and QA; apps do not need it to receive the link. Nothing
     * about deferred links is ever reported to `onError`.
     */
    public val deferredLinkStatus: StateFlow<DeferredLinkStatus> get() = deferredLinks.status

    /**
     * Callback alternative to collecting [deferredLinkStatus] (handy from Swift). [listener]
     * gets the current status first and later ones as they come, on the SDK's coroutine context.
     */
    public fun addDeferredLinkStatusListener(listener: (DeferredLinkStatus) -> Unit): Subscription {
        if (state.load().disposed) return Subscription { }
        val job = scope.launch { deferredLinks.status.collect { listener(it) } }
        return Subscription { job.cancel() }
    }

    /**
     * Switches deferred links on after the instance was created — for example once the person
     * agreed on a consent screen — and runs the automatic check once, after [start]. Does
     * nothing when the option was already on, on the JVM, or after [dispose].
     *
     * The check never delays [start], the launch link, [getInitialLink] or [createLink].
     *
     * @throws IllegalStateException on Android when no `platformContext` was given.
     */
    @Throws(IllegalStateException::class)
    public fun enableDeferredLinks() {
        if (state.load().disposed) return
        check(deferredLinks.isSupported || deferredNeedsContext == null) { deferredNeedsContext.orEmpty() }
        deferredLinks.enable()
    }

    /**
     * iOS: hands the SDK a string the person pasted — from Apple's `UIPasteControl` (iOS 16 or
     * later; tapping it is the person's consent and shows no "Allow Paste" alert) or from a
     * paste action of your own. **The SDK never reads the pasteboard itself.**
     *
     * When [text] is the link the person copied on the page before the App Store — a stored
     * link, a path link or a Firebase long link, with or without [parameterLinks] — the SDK
     * exchanges the click id in it for the link and delivers it through [links] with
     * [ResolvedDeepLink.isDeferred] set — even if a normal link was delivered earlier in this
     * launch. Anything else is [PastedLinkResult.NOT_OURS]: no request is made and the string
     * is dropped, not stored and not logged. Only the click id, the bundle identifier and the
     * SDK version are ever sent, never the pasted text.
     *
     * Needs the `deferredLinks` option and "copy link" switched on for the application in the
     * dashboard. On Android and the JVM it returns [PastedLinkResult.DISABLED].
     *
     * @throws IllegalStateException after [dispose].
     */
    @Throws(IllegalStateException::class, CancellationException::class)
    public suspend fun redeemPastedLink(text: String): PastedLinkResult {
        checkNotDisposed()
        return deferredLinks.redeemPastedLink(text)
    }

    /**
     * iOS: whether the pasteboard probably holds a web URL, so the app can decide whether to
     * show its paste button. Uses `UIPasteboard.detectPatterns`, which answers without reading
     * the content and without showing a banner or an alert. It cannot know whether the URL is
     * a link of this app. `false` when the `deferredLinks` option is off, when a deferred link
     * was already handled on this installation, and on Android and the JVM.
     */
    @Throws(CancellationException::class)
    public suspend fun pasteboardMayContainLink(): Boolean =
        !state.load().disposed && deferredLinks.pasteboardMayContainLink()

    /**
     * iOS, only with `allowProbabilisticMatching`: tells the SDK that the person moved on
     * without pasting (they left the screen with the paste button). While
     * [deferredLinkStatus] is [DeferredLinkStatus.AWAITING_PASTE] the SDK does not guess,
     * because an exact answer may be one tap away; this call, or a [redeemPastedLink] that
     * returns [PastedLinkResult.NOT_OURS], lets the matching start. Does nothing otherwise.
     */
    public fun skipPastedLink() {
        if (!state.load().disposed) deferredLinks.skipPastedLink()
    }

    /** One deferred-link request with the usual retries; `null` when no answer below 500 came. */
    private suspend fun postDeferred(path: String, body: String): HttpResponse? {
        val request = HttpRequest(
            method = "POST",
            url = "$apiBaseUrl$path",
            headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            body = body,
            timeout = timeout,
        )
        return try {
            send(request, null, "The deferred-link request timed out") { it }
        } catch (_: StrybokException) {
            null // Not reported anywhere: a later launch, or another tap on Paste, tries again.
        }
    }

    /**
     * Stops listening and releases resources: nothing is delivered afterwards, including a
     * link that was still resolving. The instance cannot be reused. Calling it again is harmless.
     */
    public fun dispose() {
        val previous = state.exchange(State(disposed = true))
        if (previous.disposed) return
        previous.subscribers.forEach { it.close() }
        scope.cancel()
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Sends [request], retrying after a timeout, a transport failure, a 5xx answer or an answer
     * for which [retryAnswer] gives the least pause before the next attempt: up to [maxRetries]
     * extra attempts, pausing [retryDelay] before the first retry and twice as long before each
     * further one (or that least pause, when it is longer). Every other answer goes to
     * [onAnswer], whose result or exception is final.
     */
    private suspend fun <T> send(
        request: HttpRequest,
        url: String?,
        timeoutMessage: String,
        retryAnswer: (HttpResponse) -> Duration? = { null },
        onAnswer: (HttpResponse) -> T,
    ): T {
        lateinit var lastError: StrybokException
        var leastPause = Duration.ZERO
        for (attempt in 0..maxRetries) {
            if (attempt > 0) delay(maxOf(retryDelay * (1 shl (attempt - 1).coerceAtMost(16)), leastPause))
            leastPause = Duration.ZERO
            checkNotDisposed()
            val response = try {
                withTimeoutOrNull(timeout) { transport.execute(request) }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive() // We were cancelled: propagate.
                lastError = StrybokNetworkException("The request was cancelled", url, e)
                continue
            } catch (_: HttpTimeoutException) {
                lastError = StrybokTimeoutException(timeoutMessage, url)
                continue
            } catch (e: Exception) {
                lastError = StrybokNetworkException("Network error", url, e)
                continue
            }
            if (response == null) {
                lastError = StrybokTimeoutException(timeoutMessage, url)
                continue
            }
            val pause = retryAnswer(response)
            if (pause != null) {
                leastPause = pause
            } else if (response.statusCode < 500) {
                return onAnswer(response)
            }
            lastError = StrybokServerException("Unexpected status ${response.statusCode}", url, response.statusCode)
        }
        throw lastError
    }

    private fun preflightFailure(field: String, message: String): StrybokValidationException =
        StrybokValidationException(message, listOf(StrybokValidationIssue(field, message)))

    /** Cheap, synchronous checks done in arrival order: ours, and not a duplicate delivery. */
    private fun accept(url: String): Boolean {
        if (state.load().disposed || !isStrybokLink(url)) return false
        normalLinkAccepted.store(true)
        return !isDuplicate(url)
    }

    /**
     * The OS (or the app) can hand over the same tap twice, e.g. as the launch link and again
     * on the stream.
     */
    private fun isDuplicate(url: String): Boolean {
        val now = timeSource.markNow()
        val previous = lastSeen.exchange(Seen(url, now))
        return previous != null && previous.url == url && now - previous.at < dedupeWindow
    }

    private suspend fun process(url: String, isInitial: Boolean) {
        try {
            val link = resolve(url)
            if (deliver(link, isInitial) && reportAppOpens) scope.launch { reportAppOpen(link) }
        } catch (e: StrybokException) {
            if (!state.load().disposed) onError?.invoke(e)
        } catch (_: DisposedException) {
            // Disposed mid-flight; nothing to deliver.
        }
    }

    /** Hands [link] to the listeners, or queues it when there are none. `false` once disposed. */
    private fun deliver(link: ResolvedDeepLink, isInitial: Boolean): Boolean {
        while (true) {
            val current = state.load()
            if (current.disposed) return false
            if (current.subscribers.isEmpty()) {
                val next = State(
                    pending = current.pending + link,
                    initial = if (isInitial) link else current.initial,
                )
                if (state.compareAndSet(current, next)) return true
            } else if (current.subscribers.count { it.trySend(link).isSuccess } > 0) {
                return true
            }
            // Lost a race with a listener attaching or detaching: look again.
        }
    }

    /** Registers a listener; it starts with everything queued so far. `null` once disposed. */
    private fun subscribe(): Channel<ResolvedDeepLink>? {
        while (true) {
            val current = state.load()
            if (current.disposed) return null
            val channel = Channel<ResolvedDeepLink>(Channel.UNLIMITED)
            current.pending.forEach { channel.trySend(it) }
            if (state.compareAndSet(current, State(subscribers = current.subscribers + channel))) {
                return channel
            }
        }
    }

    private fun unsubscribe(channel: Channel<ResolvedDeepLink>) {
        var wasLast: Boolean
        while (true) {
            val current = state.load()
            if (current.disposed || channel !in current.subscribers) return
            val rest = current.subscribers.filter { it !== channel }
            wasLast = rest.isEmpty()
            if (state.compareAndSet(current, State(rest, current.pending, current.initial))) break
        }
        channel.close()
        if (!wasLast) return // Other listeners received the same links.
        // Links the last listener did not get to (it was cancelled first) stay deliverable.
        val unconsumed = generateSequence { channel.tryReceive().getOrNull() }.toList()
        if (unconsumed.isEmpty()) return
        while (true) {
            val current = state.load()
            if (current.disposed) return
            if (current.subscribers.isEmpty()) {
                val next = State(pending = unconsumed + current.pending, initial = current.initial)
                if (state.compareAndSet(current, next)) return
            } else {
                current.subscribers.forEach { subscriber -> unconsumed.forEach { subscriber.trySend(it) } }
                return
            }
        }
    }

    /**
     * Best effort and never awaited by navigation. This is a self-reported metric (an app can
     * be modified), separate from server-side fallback visits.
     */
    private suspend fun reportAppOpen(link: ResolvedDeepLink) {
        try {
            val request = HttpRequest(
                method = "POST",
                url = "$apiBaseUrl/v1/public/events",
                headers = mapOf("Content-Type" to "application/json"),
                body = appOpenEventBody(link.linkId, platformName, STRYBOK_SDK_VERSION, link.campaign),
                timeout = timeout,
            )
            withTimeoutOrNull(timeout) { transport.execute(request) }
        } catch (_: Exception) {
            // Analytics must never affect the app.
        }
    }

    private fun checkNotDisposed() {
        if (state.load().disposed) throw DisposedException()
    }

    private companion object {
        const val MAX_ROUTE_PATH_LENGTH = 512
        const val ATTESTATION_INVALID = "ATTESTATION_INVALID"
        const val ATTESTATION_REQUIRED = "ATTESTATION_REQUIRED"
    }
}
