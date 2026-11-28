package app.zaid.flow.ui.screens.home

import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.zaid.flow.R
import app.zaid.flow.account.AccountManager
import app.zaid.flow.data.account.AccountFeedRepository
import app.zaid.flow.data.account.AccountPage
import app.zaid.flow.data.engagement.FeedInvalidationBus
import app.zaid.flow.data.feed.FeedPrefetchQueue
import app.zaid.flow.data.feed.FeedPrefetchRequest
import app.zaid.flow.data.local.CachedHomeVideo
import app.zaid.flow.data.local.HomeFeedCacheFilters
import app.zaid.flow.data.local.HomeFeedCacheRepository
import app.zaid.flow.data.local.SubscriptionRepository
import app.zaid.flow.data.local.ViewHistory
import app.zaid.flow.data.model.Video
import app.zaid.flow.data.model.toVideo
import app.zaid.flow.data.recommendation.ChannelMemoryRepository
import app.zaid.flow.data.recommendation.FeedExclusions
import app.zaid.flow.data.recommendation.FlowNeuroEngine
import app.zaid.flow.data.recommendation.GraphSeedInput
import app.zaid.flow.data.recommendation.NeuroScoring
import app.zaid.flow.data.recommendation.UserBrain
import app.zaid.flow.data.repository.YouTubeRepository
import app.zaid.flow.data.repository.needsChannelMetadata
import app.zaid.flow.data.shorts.ShortsFeedRepository
import app.zaid.flow.data.subscriptions.HomeSubscriptionUploads
import app.zaid.flow.innertube.pages.renderer.FeedItemOwner
import app.zaid.flow.ui.screens.home.chips.ChipFeedContext
import app.zaid.flow.ui.screens.home.chips.HomeChipFeeds
import app.zaid.flow.ui.screens.home.chips.HomeChipsState
import app.zaid.flow.utils.PerformanceDispatcher
import app.zaid.flow.utils.ThumbnailUrlResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

private data class Wave1FeedResults(
    val discovery: List<Pair<String, List<Video>>>,
    val related: RelatedGraphFetchResult,
)

@HiltViewModel
class HomeViewModel
    @Inject
    constructor(
        private val repository: YouTubeRepository,
        private val subscriptionRepository: SubscriptionRepository,
        private val subscriptionFeedRepository: app.zaid.flow.data.subscriptions.SubscriptionFeedRepository,
        private val shortsRepository: ShortsFeedRepository,
        private val playerPreferences: app.zaid.flow.data.local.PlayerPreferences,
        private val shortsQueueHandoff: app.zaid.flow.data.shorts.queue.ShortsQueueHandoff,
        private val feedSources: HomeFeedSources,
        private val homeSubscriptionUploads: HomeSubscriptionUploads,
        private val persistentHomeFeedCache: HomeFeedCacheRepository,
        private val viewHistory: ViewHistory,
        private val channelMemory: ChannelMemoryRepository,
        private val chipFeeds: HomeChipFeeds,
        private val accountFeed: AccountFeedRepository,
        private val accountManager: AccountManager,
        savedStateHandle: SavedStateHandle,
        @ApplicationContext private val appContext: Context,
    ) : ViewModel() {
        fun shortsShelfSource(
            shelf: List<app.zaid.flow.data.model.Video>,
            tapped: app.zaid.flow.data.model.Video,
        ) = shortsQueueHandoff.sourceForShelf(shelf, tapped)

        companion object {
            private const val TAG = "HomeViewModel"
            private const val ACCOUNT_HOME_ATTEMPTS = 5
            private const val HISTORY_FILTER_WAIT_MS = 2_000L
            private const val USER_REFRESH_DEBOUNCE_MS = 600L
            private const val MIN_FRESH_ON_REFRESH = 6
            private const val QUICK_ACCOUNT_SHORTS = SHORTS_PER_ROW * 2
            private const val QUICK_ACCOUNT_SHORTS_PAGES = 4
            private const val QUICK_SHORTS_WAIT_MS = 1_200L
            private const val SHORTS_LOOKAHEAD_VIDEOS = 12
            private const val SHORTS_TOPUP_MAX_REQUESTS = 4

            /** True once this process has made a Home request; see fetchAccountHome. */
            @Volatile private var sessionWarmedUp = false
            private const val HOME_POSTS_FALLBACK_DELAY_MS = 2_500L
            private const val HOME_POSTS_FALLBACK_CHANNELS = 8

            /** The longest the posts top-up waits for the account's Home before using the account's subscriptions. */
            private const val HOME_POSTS_ACCOUNT_WAIT_MS = 25_000L

            private const val UI_STATE_SUBSCRIPTION_TIMEOUT_MS = 5_000L
            private const val MAX_RELATED_SEEDS = 4
            private const val MIN_PAGE_SIZE = 8
            private const val LOAD_MORE_GRAPH_SEEDS = 3
            private const val MAX_SAVED_SEEDS = 5
            private const val SAVED_RELATED_SLOTS = 8

            // Never-dry load-more: fallback related pass seeded from feed + saved interests.
            private const val LOAD_MORE_FALLBACK_SEEDS = 4
            private const val FEED_SEED_POOL = 30
            private const val LATE_SUBS_MAX = 8
            private const val LATE_SUBS_PER_CHANNEL = 5

            // Before the grid reports its viewport the first screen is still in view; never shift it.
            private const val LATE_SUBS_MIN_INDEX = 5
        }

        private val relatedPickIds = ConcurrentHashMap.newKeySet<String>()

        private val channelMetadataEnrichmentInFlight =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<String>()

        private val _uiState = MutableStateFlow(HomeUiState())

        /** Set while the feed on screen is the signed-in account's own home feed rather than the on-device mix. */
        @Volatile
        private var usingAccountFeed = false

        @Volatile
        private var accountHomeContinuation: String? = null

        /** Serialises reads of [accountHomeContinuation] between the background deep fetch and scroll-driven load-more. */
        private val accountPagingLock = Mutex()
        private var accountShortsJob: Job? = null
        private var accountShortsRequest: Job? = null
        private var shortsTopUpJob: Job? = null
        private var homeColumns = 1

        init {
            // Signing in or out swaps which feed this is, so start over on a change.
            viewModelScope.launch {
                accountManager.activeId
                    .drop(1)
                    .distinctUntilChanged()
                    .collect {
                        // The previous feed (another account's, or the on-device mix) must not linger on screen.
                        usingAccountFeed = false
                        accountHomeContinuation = null
                        _uiState.update { it.copy(videos = emptyList(), shorts = emptyList(), postRows = emptyList(), accountShelves = emptyList()) }
                        HomeFeedCache.accountShelves = emptyList()
                        reloadFeed()
                    }
            }
        }

        internal val uiState: StateFlow<HomeUiState> =
            _uiState
                .map(HomeUiState::withUniqueLazyContent)
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(UI_STATE_SUBSCRIPTION_TIMEOUT_MS),
                    initialValue = _uiState.value.withUniqueLazyContent(),
                )

        private var isInitialized = false
        private val homePrefetchQueue =
            FeedPrefetchQueue(
                prefetchAheadItemCount = HOME_PREFETCH_AHEAD_VIDEO_COUNT,
                triggerRemainingItems = HOME_PREFETCH_TRIGGER_REMAINING_VIDEOS,
            )
        private val homePrefetchWorkerLock = Any()
        private var homePrefetchJob: Job? = null

        private var subsBacklog: List<Video> = emptyList()

        private var currentQueryIndex = 0
        private val discoveryQueries = mutableListOf<String>()
        private var wave2Job: Job? = null
        private var feedJob: Job? = null
        private var subsTopUpJob: Job? = null
        private var channelMemoryJob: Job? = null

        // The memory lane's share of the first page; late uploads and load-more pages stay within it.
        private var channelMemoryQuota = 0

        @Volatile
        private var lastVisibleVideoIndex = -1
        private var savedInterestJob: Job? = null

        private val watchedVideoIds = MutableStateFlow<Set<String>>(emptySet())
        private val watchedShortIds = MutableStateFlow<Set<String>>(emptySet())

        // Declared above init: the first load starts there and waits on this before it filters.
        private val historyFilterReady = kotlinx.coroutines.CompletableDeferred<Unit>()

        /** The chips above the feed and what the selected one shows. */
        internal val chips: StateFlow<HomeChipsState> = chipFeeds.state

        fun selectChip(key: String) = chipFeeds.select(key)

        fun refreshSelectedChip() = chipFeeds.refreshSelected()

        fun enrichChipVideo(video: Video) = chipFeeds.enrichVisible(video)

        init {
            chipFeeds.attach(
                scope = viewModelScope,
                savedState = savedStateHandle,
                context = ChipFeedContext(::cacheFilters, ::feedExclusions) { watchedVideoIds.value },
            )
            if (HomeFeedCache.isFresh(accountManager.activeId.value)) {
                _uiState.update {
                    it.copy(
                        videos = HomeFeedCache.videos,
                        shorts = HomeFeedCache.shorts,
                        isLoading = false,
                        postRows = HomeFeedCache.postRows,
                        accountShelves = HomeFeedCache.accountShelves,
                        hasMorePages = !accountFeed.isActive || HomeFeedCache.continuation != null,
                        isFlowFeed = true,
                        lastRefreshTime = HomeFeedCache.timestamp,
                    )
                }
                if (accountFeed.isActive) {
                    // A restored account feed must keep paging through the account's Home, not the on-device mix.
                    usingAccountFeed = true
                    accountHomeContinuation = HomeFeedCache.continuation
                }
                if (HomeFeedCache.postRows.size < MAX_HOME_POSTS_ROWS) loadHomePosts(force = false)
            } else {
                // Signed in, what was saved is the on-device mix from before; showing it first is what made
                // the account's feed appear only after a manual refresh.
                // No saved feed is shown first: Home always loads fresh.
                loadFlowFeed(forceRefresh = true)
            }
        }

        fun initialize(context: Context) {
            if (isInitialized) return
            isInitialized = true

            viewModelScope.launch(PerformanceDispatcher.diskIO) {
                combine(
                    viewHistory.getVideoHistoryFlow(),
                    playerPreferences.hideWatchedVideosFromHome,
                    playerPreferences.watchedThreshold,
                    playerPreferences.continueWatchingEnabled,
                    playerPreferences.hideWatchedShorts,
                ) { history, hideWatched, threshold, continueWatchingEnabled, hideWatchedShorts ->
                    filterHomeHistory(
                        history = history,
                        hideWatchedVideos = hideWatched,
                        watchedThreshold = threshold,
                        continueWatchingEnabled = continueWatchingEnabled,
                        hideWatchedShorts = hideWatchedShorts,
                    )
                }.collect { result ->
                    watchedVideoIds.value = result.watchedVideoIds
                    watchedShortIds.value = result.watchedShortIds
                    historyFilterReady.complete(Unit)
                    _uiState.update { state ->
                        // Signed in, the home is exactly YouTube's list in YouTube's order; a watch must
                        // not make cards vanish from it (youtube.com keeps showing them too).
                        // watchedVideoIds is empty unless "hide watched videos" is on, so the account's
                        // list obeys the setting too and is otherwise left exactly as YouTube ordered it.
                        val videos = state.videos.filterWatched(result.watchedVideoIds)
                        val shorts = state.shorts.filterWatched(result.watchedShortIds)
                        if (videos != state.videos || shorts != state.shorts) {
                            HomeFeedCache.update(videos, shorts)
                        }
                        state.copy(
                            videos = videos,
                            shorts = shorts,
                            continueWatchingVideos = result.continueWatchingVideos,
                        )
                    }
                }
            }

            viewModelScope.launch {
                FlowNeuroEngine.initialize(context)
            }

            viewModelScope.launch {
                FeedInvalidationBus.events.collect { event ->
                    when (event) {
                        is FeedInvalidationBus.Event.ChannelBlocked -> {
                            dropChannelFromFeed(event.channelId, event.videoId)
                        }

                        is FeedInvalidationBus.Event.ChannelUnsubscribed -> {
                            dropChannelFromFeed(event.channelId)
                        }

                        is FeedInvalidationBus.Event.NotInterested -> {
                            HomeFeedCache.filterOut(videoId = event.videoId)
                            subsBacklog = subsBacklog.filter { it.id != event.videoId && it.channelId != event.channelId }
                            viewModelScope.launch(PerformanceDispatcher.networkIO) {
                                persistentHomeFeedCache.deleteVideo(event.videoId)
                            }
                            _uiState.update { state ->
                                state.copy(
                                    videos = state.videos.filter { it.id != event.videoId },
                                    shorts = state.shorts.filter { it.id != event.videoId },
                                )
                            }
                            // Full clear — topic signals changed, discovery queries will differ
                            shortsRepository.clearCaches()
                        }

                        is FeedInvalidationBus.Event.MarkedWatched -> {
                            HomeFeedCache.filterOut(videoId = event.videoId)
                            viewModelScope.launch(PerformanceDispatcher.networkIO) {
                                persistentHomeFeedCache.deleteVideo(event.videoId)
                            }
                            _uiState.update { state ->
                                state.copy(
                                    videos = state.videos.filter { it.id != event.videoId },
                                    shorts = state.shorts.filter { it.id != event.videoId },
                                )
                            }
                        }
                    }
                }
            }

            viewModelScope.launch {
                playerPreferences.homeSubscriptionsEnabled
                    .distinctUntilChanged()
                    .drop(1)
                    .collect { reloadFeed() }
            }

            viewModelScope.launch {
                playerPreferences.effectiveHomeShortsShelfEnabled.distinctUntilChanged().drop(1).collect { enabled ->
                    if (!enabled) {
                        _uiState.update { it.copy(shorts = emptyList()) }
                    } else if (_uiState.value.shorts.isEmpty() && !_uiState.value.isLoading) {
                        reloadFeed()
                    }
                }
            }
        }

        fun onHomeVisible() {
            val state = _uiState.value
            startHomePrefetch(
                homePrefetchQueue.onVisible(
                    currentItemCount = state.videos.size,
                    feedReady = state.isReadyForPrefetch(),
                ),
            )
        }

        fun onHomeHidden() {
            homePrefetchQueue.onHidden()
            synchronized(homePrefetchWorkerLock) {
                homePrefetchJob?.cancel()
            }

            wave2Job?.cancel()
            savedInterestJob?.cancel()
            _uiState.update { it.copy(isLoadingMore = false) }
        }

        /** The grid's column count determines how many Shorts shelves fit in the upcoming viewport. */
        fun onHomeColumnsChanged(columns: Int) {
            val safe = columns.coerceAtLeast(1)
            if (safe == homeColumns) return
            homeColumns = safe
            requestShortsTopUp()
        }

        /**
         * Fetches only enough additional Shorts for the visible area and a 12-video lookahead.
         * Requests are bounded so an exhausted feed cannot cause an endless loop.
         */
        private fun requestShortsTopUp() {
            val state = _uiState.value
            if (!usingAccountFeed || state.isLoading || state.videos.isEmpty()) return
            if (shortsTopUpJob?.isActive == true) return
            if (shortsNeeded(state) <= state.shorts.size) return
            shortsTopUpJob = viewModelScope.launch(PerformanceDispatcher.networkIO) {
                runCatching { fillShortsToDemand() }
            }
        }

        private fun shortsSlotsUpTo(videoCount: Int, columns: Int): Int {
            val safeColumns = columns.coerceAtLeast(1)
            return (videoCount + safeColumns - 1) / safeColumns
        }

        private fun shortsNeeded(state: HomeUiState): Int {
            val reach = (lastVisibleVideoIndex + 1 + SHORTS_LOOKAHEAD_VIDEOS).coerceIn(0, state.videos.size)
            return shortsSlotsUpTo(reach, homeColumns) * SHORTS_PER_ROW
        }

        private suspend fun fillShortsToDemand() {
            if (!playerPreferences.effectiveHomeShortsShelfEnabled.first()) return
            val exclusions = feedExclusions()
            var requests = 0
            var empty = 0
            while (requests++ < SHORTS_TOPUP_MAX_REQUESTS && empty < 2) {
                if (!usingAccountFeed || _uiState.value.shorts.size >= shortsNeeded(_uiState.value)) return
                app.zaid.flow.utils.PlaybackDataGate.awaitNoVideo()
                val known = _uiState.value.shorts.mapTo(HashSet()) { it.id }
                val fresh = runCatching { shortsRepository.nextPage() }
                    .getOrDefault(emptyList())
                    .map { it.toVideo() }
                    .filter { it.id !in known }
                    .filterNot(exclusions::hidesFromRecommendations)
                    .filterWatched(watchedShortIds.value)
                if (fresh.isEmpty()) {
                    empty++
                    continue
                }
                empty = 0
                _uiState.update { state ->
                    state.copy(shorts = (state.shorts + fresh).distinctBy { it.id })
                }
                HomeFeedCache.update(_uiState.value.videos, _uiState.value.shorts)
            }
        }

        fun onHomeViewportChanged(lastVisibleVideoIndex: Int) {
            this.lastVisibleVideoIndex = lastVisibleVideoIndex
            requestShortsTopUp()
            val state = _uiState.value
            if (!state.isReadyForPrefetch()) return
            startHomePrefetch(
                homePrefetchQueue.onViewportChanged(
                    currentItemCount = state.videos.size,
                    lastVisibleItemIndex = lastVisibleVideoIndex,
                ),
            )
        }

        private fun HomeUiState.isReadyForPrefetch(): Boolean = videos.isNotEmpty() && !isLoading && isFlowFeed && hasMorePages

        private fun startHomePrefetch(request: FeedPrefetchRequest?) {
            request ?: return
            val worker =
                synchronized(homePrefetchWorkerLock) {
                    if (homePrefetchJob?.isCompleted == false) return
                    viewModelScope
                        .launch(
                            context = PerformanceDispatcher.networkIO,
                            start = CoroutineStart.LAZY,
                        ) {
                            drainHomePrefetchQueue(request.generation)
                        }.also { homePrefetchJob = it }
                }
            worker.start()
        }

        private suspend fun drainHomePrefetchQueue(generation: Int) {
            var pagesLoaded = 0
            var emptyPageAttempts = 0
            var allowRestart = true
            try {
                wave2Job?.takeIf { it.isActive }?.join()
                while (pagesLoaded < HOME_PREFETCH_MAX_PAGES_PER_RUN) {
                    val state = _uiState.value
                    val request = homePrefetchQueue.currentRequest(state.videos.size) ?: break
                    if (request.generation != generation || !state.hasMorePages) break

                    _uiState.update { it.copy(isLoadingMore = true) }
                    if (loadNextPrefetchPage(generation)) {
                        pagesLoaded++
                        continue
                    }

                    // A page that appended nothing leaves the feed at the same length, so the
                    // viewport index cannot change and nothing would re-arm this queue. Retry a
                    // few times — each attempt rotates queries and seeds — before giving up.
                    emptyPageAttempts++
                    if (emptyPageAttempts >= HOME_PREFETCH_EMPTY_PAGE_RETRIES) {
                        allowRestart = false
                        break
                    }
                    delay(HOME_PREFETCH_EMPTY_PAGE_BACKOFF_MS * emptyPageAttempts)
                }
                if (pagesLoaded >= HOME_PREFETCH_MAX_PAGES_PER_RUN) {
                    allowRestart = false
                }
            } catch (cancellation: CancellationException) {
                allowRestart = false
                throw cancellation
            } finally {
                val workerJob = currentCoroutineContext()[Job]
                val ownsLoadingState =
                    synchronized(homePrefetchWorkerLock) {
                        if (homePrefetchJob === workerJob) {
                            homePrefetchJob = null
                            true
                        } else {
                            false
                        }
                    }
                if (ownsLoadingState) {
                    _uiState.update { it.copy(isLoadingMore = false) }
                    if (allowRestart) {
                        startHomePrefetch(homePrefetchQueue.currentRequest(_uiState.value.videos.size))
                    }
                }
            }
        }

        private fun resetHomePrefetch() {
            homePrefetchQueue.reset()
            synchronized(homePrefetchWorkerLock) {
                homePrefetchJob?.cancel()
            }
            _uiState.update { it.copy(isLoadingMore = false) }
        }

        fun removeContinueWatchingEntry(videoId: String) {
            viewModelScope.launch {
                viewHistory.clearVideoHistory(videoId)
            }
        }

        private fun dropChannelFromFeed(
            channelId: String,
            videoId: String? = null,
        ) {
            HomeFeedCache.filterOut(channelId = channelId, videoId = videoId)
            subsBacklog = subsBacklog.filter { it.channelId != channelId }
            viewModelScope.launch(PerformanceDispatcher.networkIO) {
                persistentHomeFeedCache.deleteChannel(channelId)
                videoId?.let { persistentHomeFeedCache.deleteVideo(it) }
            }
            _uiState.update { state ->
                state.copy(
                    videos = state.videos.filter { it.id != videoId && it.channelId != channelId },
                    shorts = state.shorts.filter { it.id != videoId && it.channelId != channelId },
                )
            }
            // Targeted eviction — preserves other channel caches in discovery engine
            shortsRepository.evictChannel(channelId)
        }

        private suspend fun subscriptionScope(): HomeSubscriptionScope =
            HomeSubscriptionScope.of(
                subscriptions = subscriptionRepository.getAllSubscriptionIds(),
                showOnHome = playerPreferences.homeSubscriptionsEnabled.first(),
            )

        private suspend fun feedExclusions(): FeedExclusions =
            runCatching { FlowNeuroEngine.feedExclusions() }
                .getOrDefault(FeedExclusions.NONE)
                .hidingChannels(subscriptionScope().hidden)

        private suspend fun cacheFilters(): HomeFeedCacheFilters =
            HomeFeedCacheFilters(watchedVideoIds = watchedVideoIds.value, exclusions = feedExclusions())

        private fun hydratePersistentHomeFeed() {
            viewModelScope.launch(PerformanceDispatcher.networkIO) {
                val cached =
                    runCatching {
                        persistentHomeFeedCache.loadLastFeed(cacheFilters())
                    }.getOrElse { emptyList() }
                if (cached.isEmpty()) return@launch
                val hydratedCached = repository.enrichLikelyCollabAvatarStacks(cached, limit = 8)

                _uiState.update { state ->
                    if (state.videos.isNotEmpty()) return@update state
                    val videos = hydratedCached.filterWatched(watchedVideoIds.value)
                    HomeFeedCache.update(videos, state.shorts)
                    state.copy(
                        videos = videos,
                        isFlowFeed = true,
                        error = null,
                        lastRefreshTime = System.currentTimeMillis(),
                    )
                }
                enrichVisibleChannelMetadata(hydratedCached)?.let {
                    persistentHomeFeedCache.saveLastFeed(it)
                }
            }
        }

        private var postsJob: Job? = null

        private val postCommentsController = app.zaid.flow.ui.screens.channel.ChannelCommunityController(viewModelScope)
        internal val postCommentsState = postCommentsController.state

        fun openPostComments(post: app.zaid.flow.innertube.pages.renderer.CommunityPost) = postCommentsController.openComments(post)

        fun closePostComments() = postCommentsController.closeComments()

        fun loadMorePostComments() = postCommentsController.loadMoreComments()

        fun loadPostCommentReplies(comment: app.zaid.flow.data.model.Comment) =
            postCommentsController.loadReplies(comment, append = false)

        fun loadMorePostCommentReplies(comment: app.zaid.flow.data.model.Comment) =
            postCommentsController.loadReplies(comment, append = true)

        fun postPostComment(
            text: String,
            onDone: (Result<Unit>) -> Unit,
        ) {
            viewModelScope.launch {
                onDone(
                    app.zaid.flow.account.AccountActions
                        .postComment(app.zaid.flow.innertube.YouTube.COMMUNITY_COMMENT_KEY, text),
                )
            }
        }

        /**
         * Posts normally come from the account's own Home feed (see [absorbPosts]), but YouTube rarely puts
         * any there. When none have arrived shortly after the feed loads, read the latest posts of a few
         * subscribed channels instead, so the posts rows are not left empty.
         */
        private fun loadHomePosts(force: Boolean) {
            if (force) {
                _uiState.update { it.copy(postRows = emptyList()) }
                HomeFeedCache.postRows = emptyList()
            }
            postsJob?.cancel()
            postsJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    kotlinx.coroutines.delay(HOME_POSTS_FALLBACK_DELAY_MS)
                    // Posts are an extra: they wait while a video plays rather than share its data.
                    app.zaid.flow.utils.PlaybackDataGate.awaitNoVideo()
                    // Signed in, the account's own Home comes first: its posts (absorbPosts) are the account's
                    // real ones. Topping up while it is still loading filled every row with other channels'
                    // posts, and the account's own then arrived with no room left to show.
                    if (accountFeed.isActive) {
                        feedJob?.let { job ->
                            kotlinx.coroutines.withTimeoutOrNull(HOME_POSTS_ACCOUNT_WAIT_MS) { job.join() }
                        }
                    }
                    // Home shows exactly MAX_HOME_POSTS_ROWS posts rows; top up whatever the account's Home left short.
                    if (_uiState.value.postRows.size >= MAX_HOME_POSTS_ROWS) {
                        app.zaid.flow.utils.HomeFeedLog.d("posts", "Home already has ${_uiState.value.postRows.size} posts rows; no top-up needed")
                        return@launch
                    }
                    // Signed in, the account's own Home already carried every post YouTube wanted on it. Asking for the
                    // whole subscription list and then each channel's posts page only to fill the last row cost a
                    // dozen requests per refresh for content the viewer never asked for, so nothing is added.
                    if (accountFeed.isActive) {
                        app.zaid.flow.utils.HomeFeedLog.d("posts", "signed in: no top-up requests, only the posts Home itself carried")
                        return@launch
                    }
                    val accountChannels =
                        if (accountFeed.isActive) {
                            accountFeed
                                .subscribedChannels()
                                ?.channels
                                .orEmpty()
                                .map { HomePostChannel(it.id, it.name, it.thumbnailUrl) }
                        } else {
                            emptyList()
                        }
                    // Signed in, only the account's own subscriptions are used: the local list can belong to
                    // another account or to before sign-in, and its posts would not be the account's.
                    val channels =
                        (
                            if (accountFeed.isActive) {
                                accountChannels
                            } else {
                                runCatching { subscriptionRepository.getAllSubscriptions().first() }
                                    .getOrDefault(emptyList())
                                    .map { HomePostChannel(it.channelId, it.channelName, it.channelThumbnail) }
                            }
                        ).shuffled()
                            .take(HOME_POSTS_FALLBACK_CHANNELS)
                    app.zaid.flow.utils.HomeFeedLog.d("posts", "top-up from ${if (accountFeed.isActive) "your YouTube subscriptions" else "local subscriptions"}: ${channels.size} channels picked (account list had ${accountChannels.size})")
                    if (channels.isEmpty()) return@launch
                    val rows =
                        supervisorScope {
                            channels
                                .map { channel ->
                                    async {
                                        val posts =
                                            runCatching {
                                                app.zaid.flow.innertube.YouTube
                                                    .communityPosts(channel.id, channel.name, channel.thumbnail)
                                                    .getOrNull()
                                                    ?.posts
                                                    .orEmpty()
                                                    .take(HOME_POSTS_PER_ROW)
                                            }.getOrDefault(emptyList())
                                        if (posts.isEmpty()) {
                                            null
                                        } else {
                                            HomePostRow(channel.id, channel.name, channel.thumbnail, posts)
                                        }
                                    }
                                }.awaitAll()
                                .filterNotNull()
                        }
                    app.zaid.flow.utils.HomeFeedLog.d("posts", "channels with posts: ${rows.size} (${rows.joinToString { it.channelName.take(14) + ":" + it.posts.size }})")
                    if (rows.isEmpty()) return@launch
                    _uiState.update { state ->
                        if (state.postRows.size >= MAX_HOME_POSTS_ROWS) {
                            state
                        } else {
                            val known = state.postRows.flatMapTo(HashSet()) { r -> r.posts.map { it.id } }
                            val extra = rows.filter { row -> row.posts.none { it.id in known } }
                            state.copy(postRows = (state.postRows + extra).take(MAX_HOME_POSTS_ROWS))
                        }
                    }
                    HomeFeedCache.postRows = _uiState.value.postRows
                }
        }

        /** Keeps the titled shelves of this page of the account's Home as rows; a shelf already shown is refreshed, a dismissed one stays gone. */
        private fun absorbShelves(page: AccountPage?) {
            val fresh =
                page
                    ?.shelves
                    .orEmpty()
                    .filter { it.title.lowercase() !in HomeFeedCache.dismissedShelfTitles }
                    .map { HomeAccountShelf(it.title, it.videos, it.dismissToken) }
            if (fresh.isEmpty()) return
            _uiState.update { state ->
                val byId = state.accountShelves.associateByTo(LinkedHashMap()) { it.id }
                fresh.forEach { byId[it.id] = it }
                state.copy(accountShelves = byId.values.toList())
            }
            HomeFeedCache.accountShelves = _uiState.value.accountShelves
        }

        /** The cross on a shelf: gone from Home now, and YouTube told the account is not interested so it stops returning. */
        internal fun dismissAccountShelf(shelf: HomeAccountShelf) {
            HomeFeedCache.dismissedShelfTitles = HomeFeedCache.dismissedShelfTitles + shelf.title.lowercase()
            _uiState.update { state -> state.copy(accountShelves = state.accountShelves.filterNot { it.id == shelf.id }) }
            HomeFeedCache.accountShelves = _uiState.value.accountShelves
            shelf.dismissToken?.let { token ->
                viewModelScope.launch { app.zaid.flow.account.AccountActions.dismissShelf(token) }
            }
        }

        /** Adds the posts YouTube put in this page of the account's Home, [HOME_POSTS_PER_ROW] per Home row. */
        private fun absorbPosts(page: AccountPage?) {
            absorbShelves(page)
            val fresh = page?.posts.orEmpty()
            app.zaid.flow.utils.HomeFeedLog.d("posts", "account Home carried ${fresh.size} posts")
            if (fresh.isEmpty()) return
            _uiState.update { state ->
                val known = state.postRows.flatMapTo(HashSet()) { r -> r.posts.map { it.id } }
                val all = state.postRows.flatMap { it.posts } + fresh.filter { it.id !in known }
                state.copy(
                    postRows =
                        all.chunked(HOME_POSTS_PER_ROW).mapIndexed { i, posts ->
                            HomePostRow("home_posts_$i", "", "", posts)
                        },
                )
            }
            HomeFeedCache.postRows = _uiState.value.postRows
        }

        fun loadFlowFeed(forceRefresh: Boolean = false) {
            loadHomePosts(forceRefresh)
            if (_uiState.value.isLoading && !forceRefresh) return

            wave2Job?.cancel()
            savedInterestJob?.cancel()
            feedJob?.cancel()
            accountShortsJob?.cancel()
            accountShortsJob = null
            accountShortsRequest?.cancel()
            accountShortsRequest = null
            shortsTopUpJob?.cancel()
            shortsTopUpJob = null
            subsTopUpJob?.cancel()
            channelMemoryJob?.cancel()
            _uiState.update { it.copy(isLoading = true, error = null) }

            feedJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    try {
                        if (loadAccountFeed()) return@launch
                        if (accountFeed.isActive) {
                            // Signed in, Home is the account's feed and nothing else: never swap in the
                            // on-device mix. Keep what is on screen, or settle empty with an error + refresh.
                            android.util.Log.w("AccountFeed", "Account home unavailable")
                            accountHomeContinuation = null
                            // YouTube no longer recognises the saved session: what it would serve is the anonymous
                            // feed, so say that rather than a generic failure the viewer would just retry.
                            val failureMessage =
                                if (accountFeed.sessionRejected) R.string.error_account_session_expired else R.string.error_failed_to_load_feed
                            if (_uiState.value.videos.isNotEmpty()) {
                                // The old feed stays, but say so: a silent failure looks like a refresh that did nothing.
                                withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    android.widget.Toast
                                        .makeText(appContext, failureMessage, android.widget.Toast.LENGTH_SHORT)
                                        .show()
                                }
                            }
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    isRefreshing = false,
                                    hasMorePages = false,
                                    error = if (it.videos.isEmpty()) appContext.getString(failureMessage) else null,
                                )
                            }
                            return@launch
                        }
                        discoveryQueries.clear()
                        // A refresh restarts the discovery tree at its roots (broad pass);
                        // load-more regenerations then dig deeper per cluster.
                        discoveryQueries.addAll(FlowNeuroEngine.generateDiscoveryQueries(resetDepth = true))
                        currentQueryIndex = 0

                        val userSubs = subscriptionScope().boosted
                        val region = playerPreferences.trendingRegion.first()
                        val fetchStart = System.currentTimeMillis()

                        // ── Wave 1: first 3 queries + related lanes; subscriptions come from the store ──
                        val wave1QueryCount = discoveryQueries.size.coerceAtMost(3)
                        val wave1Queries = discoveryQueries.take(wave1QueryCount)
                        currentQueryIndex = wave1QueryCount

                        val results =
                            supervisorScope {
                                val deferredDiscovery =
                                    async {
                                        wave1Queries
                                            .map { query ->
                                                async {
                                                    query to
                                                        runCatching {
                                                            repository.searchVideos(query).first
                                                        }.getOrElse { emptyList() }
                                                }
                                            }.awaitAll()
                                    }

                                // ── Related-graph lane: harvest /next neighbours of recent positives ──
                                val deferredRelated =
                                    async {
                                        val seedInputs = feedSources.historySeedInputs()
                                        val longTermInputs = feedSources.longTermSeedInputs()
                                        val seedIds = FlowNeuroEngine.selectRelatedSeeds(seedInputs, MAX_RELATED_SEEDS, longTermInputs)
                                        feedSources.fetchRelatedGraph(seedInputs + longTermInputs, seedIds, ::cacheFilters)
                                    }

                                Wave1FeedResults(
                                    discovery = deferredDiscovery.await(),
                                    related = deferredRelated.await(),
                                )
                            }

                        val discoveryPairs = results.discovery
                        val rawDiscovery = discoveryPairs.flatMap { it.second }
                        val relatedFetch = results.related
                        val rawRelated = relatedFetch.candidates

                        // Stale-query feedback: queries whose results are mostly
                        // already-shown get skipped by the next generation cycle.
                        reportQueryNovelty(discoveryPairs)

                        Log.d(TAG, "Wave 1 fetch completed in ${System.currentTimeMillis() - fetchStart}ms")

                        val subAvatarMap: Map<String, String> =
                            runCatching {
                                subscriptionRepository
                                    .getAllSubscriptions()
                                    .first()
                                    .filter {
                                        it.channelThumbnail.isNotEmpty() &&
                                            !ThumbnailUrlResolver.isUnusableChannelAvatar(it.channelThumbnail)
                                    }.associate { it.channelId to it.channelThumbnail }
                            }.getOrElse { emptyMap() }

                        // Extract shorts from all sources for the shelf, ranked by FlowNeuro
                        val now = System.currentTimeMillis()
                        val brain = FlowNeuroEngine.getBrainSnapshot()
                        val taste = feedTasteProfile(brain, FlowNeuroEngine.getPersona(brain))

                        val exclusions = feedExclusions()
                        // Subscriptions come from the store, which is local: the network top-up runs
                        // after first paint and never holds the feed back.
                        val storedFeed =
                            if (userSubs.isEmpty()) {
                                emptyList()
                            } else {
                                runCatching { subscriptionFeedRepository.observeFeed().first() }.getOrDefault(emptyList())
                            }
                        val feedShorts =
                            (storedFeed.storedSubscriptionReels(now) + rawDiscovery.extractShorts())
                                .distinctBy { it.id }
                                .filterWatched(watchedShortIds.value)
                                .filterRecentHomeSuggestion(now)
                                .filterNot(exclusions::hidesFromRecommendations)
                        if (feedShorts.isNotEmpty() && playerPreferences.effectiveHomeShortsShelfEnabled.first()) {
                            // A refresh replaces the shelf; appending kept the same reels at its front.
                            val rankedShorts =
                                FlowNeuroEngine
                                    .rank(feedShorts, userSubs)
                                    .recentlyShownLast { NeuroScoring.isRecentlySeen(brain.feedHistory[it], now) }
                            _uiState.update { state -> state.copy(shorts = rankedShorts) }
                        }

                        val watched = watchedVideoIds.value
                        // Cached uploads only: the network refresh runs after first paint.
                        val rawMemory = runCatching { channelMemory.storedUploads(now) }.getOrDefault(emptyList())
                        val lanes =
                            buildHomeFeedLanes(
                                rawSubs = storedFeed.storedSubscriptionVideos(now),
                                rawDiscovery = rawDiscovery,
                                rawMemory = rawMemory,
                                rawRelated = rawRelated,
                                rssFeed = storedFeed,
                                watched = watched,
                                exclusions = exclusions,
                                isRecentlyShown = { id -> NeuroScoring.isRecentlySeen(brain.feedHistory[id], now) },
                                taste = taste,
                                now = now,
                                freshSlotTarget = dynamicFreshSubSlots(userSubs.size),
                                subAvatarMap = subAvatarMap,
                                rank = { pool -> FlowNeuroEngine.rank(pool, userSubs) },
                            )

                        Log.d(
                            TAG,
                            "Flow candidates: subs=${lanes.subsPoolSize}, discovery=${lanes.discoveryPoolSize}, " +
                                "memory=${lanes.memoryPoolSize}, related=${rawRelated.size}, subCount=${userSubs.size}",
                        )

                        val mix =
                            assembleHomeFeed(
                                lanes = lanes,
                                onScreenIds = _uiState.value.videos.mapTo(HashSet()) { it.id },
                                subCount = userSubs.size,
                                totalInteractions = brain.totalInteractions,
                            )
                        val finalMix = mix.videos
                        subsBacklog = mix.subsBacklog
                        channelMemoryQuota = mix.quotas[FeedSource.CHANNEL_MEMORY] ?: 0
                        val memoryIds =
                            mix.sourceMix.items
                                .filter { it.source == FeedSource.CHANNEL_MEMORY }
                                .mapTo(HashSet()) { it.video.id }
                        relatedPickIds.clear()
                        mix.sourceMix.items
                            .filter { it.source == FeedSource.RELATED }
                            .mapTo(relatedPickIds) { it.video.id }

                        if (finalMix.isEmpty()) {
                            settleWithoutFeed()
                            return@launch
                        }
                        val relatedMetrics =
                            buildRelatedLaneMetrics(
                                seedInputs = relatedFetch.seedInputs,
                                seedIds = relatedFetch.seedIds,
                                fetchedPerSeed = relatedFetch.fetchedPerSeed,
                                mergedRelatedCandidates = rawRelated,
                                filteredRelatedCandidates = lanes.relatedCandidates,
                                selectedSourceCounts = mix.selectedSourceCounts,
                                finalFeedCount = finalMix.size,
                                finalRelatedVideoIds =
                                    mix.sourceMix.items
                                        .filter { it.source == FeedSource.RELATED }
                                        .mapTo(HashSet()) { it.video.id },
                                brain = brain,
                            )
                        Log.d(TAG, relatedMetrics.toLogString())

                        Log.d(
                            TAG,
                            "Flow mix: freshLane=${mix.freshAdded}, final=${finalMix.size}, " +
                                "quotas=${mix.quotas}, selected=${mix.sourceMix.sourceCounts}",
                        )

                        val spacedMix =
                            repository.enrichLikelyCollabAvatarStacks(
                                spaceByChannel(finalMix),
                                limit = 8,
                            )
                        val renderedIds = spacedMix.mapTo(HashSet()) { it.id }
                        val reserveCandidates =
                            cacheRelatedCandidates(lanes.bestRelated, lanes.relatedMetadata, renderedIds) +
                                cacheCandidates(FeedSource.DISCOVERY, lanes.bestDiscovery, renderedIds) +
                                cacheCandidates(FeedSource.SUBS, lanes.bestSubs, renderedIds)
                        var visibleFeed = emptyList<Video>()
                        _uiState.update { state ->
                            visibleFeed = spacedMix.filterWatched(watchedVideoIds.value)
                            state.copy(
                                videos = visibleFeed,
                                channelMemoryVideoIds = memoryIds,
                                isLoading = false,
                                isRefreshing = false,
                                hasMorePages = true,
                                isFlowFeed = true,
                                lastRefreshTime = now,
                            )
                        }
                        HomeFeedCache.update(visibleFeed, _uiState.value.shorts)
                        HomeFeedCache.accountId = null
                        persistentHomeFeedCache.saveLastFeed(spacedMix)
                        persistentHomeFeedCache.saveReserve(reserveCandidates)
                        enrichVisibleChannelMetadata(spacedMix)?.let {
                            persistentHomeFeedCache.saveLastFeed(it)
                        }

                        // Enrich (post-paint) with related neighbours of saved/watched videos.
                        enrichFeedWithSavedInterest(userSubs, taste)

                        startWave2Discovery(finalMix, userSubs, taste)
                        startSubscriptionTopUp(userSubs, storedFeed)
                        startChannelMemoryRefresh(userSubs)
                        chipFeeds.refreshChips()
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (e: Exception) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                isRefreshing = false,
                                error = appContext.getString(R.string.error_failed_to_load_feed),
                            )
                        }
                        settleWithoutFeed()
                    }
                }
        }

        /**
         * Signed in, the home feed is the account's own recommendations from youtube.com. Returns false
         * when nobody is signed in or the account feed is unavailable, and the on-device mix runs instead.
         */
        private suspend fun loadAccountFeed(): Boolean {
            accountHomeContinuation = null
            if (!accountFeed.isActive) {
                app.zaid.flow.utils.HomeFeedLog.warn("feed", "not signed in (no account cookie): using the on-device mix, NOT your YouTube Home")
                usingAccountFeed = false
                return false
            }
            app.zaid.flow.utils.HomeFeedLog.d("feed", "load account Home: signed in, refresh starts")
            // Fetch the independent Shorts recommendation sequence alongside Home. The Home response remains
            // the primary source; this feed supplements it and follows its own continuation for shelf depth.
            val shortsHead =
                if (playerPreferences.effectiveHomeShortsShelfEnabled.first()) {
                    viewModelScope.async(PerformanceDispatcher.networkIO) {
                        runCatching {
                            shortsRepository.shelfReels(QUICK_ACCOUNT_SHORTS, QUICK_ACCOUNT_SHORTS_PAGES)
                                .map { it.toVideo() }
                        }.getOrDefault(emptyList())
                    }
                } else {
                    null
                }
            accountShortsRequest = shortsHead
            val page = fetchAccountHome()
            if (page == null) {
                shortsHead?.cancel()
                accountShortsRequest = null
                app.zaid.flow.utils.HomeFeedLog.fail("feed", "no usable account Home from any source")
                return false
            }
            app.zaid.flow.utils.HomeFeedLog.d("feed", "using page: ${page.videos.size} videos, loggedIn=${page.loggedIn}, more=${page.continuation != null}")
            // The watched sets must be in before anything is filtered; a stalled history never blocks Home.
            withTimeoutOrNull(HISTORY_FILTER_WAIT_MS) { historyFilterReady.await() }
            val exclusions = feedExclusions()
            // The account's home in its own order. Watched videos are dropped only when the viewer
            // turned "hide watched videos" on (the set is empty otherwise), plus what they blocked.
            val accountVideos =
                page.videos
                    .filterNot { it.isShort || exclusions.hidesFromRecommendations(it) }
                    .filterWatched(watchedVideoIds.value)
            // A refresh must visibly change the feed: videos the viewer was already looking at go behind
            // the new ones (each group keeps YouTube's own order), so a repeat page never looks like no refresh.
            val previousIds = _uiState.value.videos.mapTo(HashSet()) { it.id }
            var pageContinuation = page.continuation
            var pool = accountVideos
            var homeShorts = page.videos.filter { it.isShort }
            // YouTube can answer a reload with mostly the same page. When almost nothing is new, the next page of
            // the same feed is read too, so the top of the feed visibly changes instead of looking untouched.
            if (previousIds.isNotEmpty() && pool.count { it.id !in previousIds } < MIN_FRESH_ON_REFRESH) {
                val token = pageContinuation
                if (token != null) {
                    val extra = runCatching { accountFeed.home(token) }.getOrNull()
                    if (extra != null) {
                        pageContinuation = extra.continuation
                        homeShorts = homeShorts + extra.videos.filter { it.isShort }
                        pool =
                            (pool + extra.videos.filterNot { it.isShort || exclusions.hidesFromRecommendations(it) }.filterWatched(watchedVideoIds.value))
                                .distinctBy { it.id }
                    }
                }
            }
            val accountVideosAll = pool
            val videos =
                if (previousIds.isEmpty()) {
                    accountVideosAll
                } else {
                    val (seen, unseen) = accountVideosAll.partition { it.id in previousIds }
                    unseen + seen
                }
            app.zaid.flow.utils.HomeFeedLog.d(
                "feed",
                "filtered: page=${page.videos.size} nonShort=${page.videos.count { !it.isShort }} " +
                    "kept=${accountVideos.size} hiddenOrBlockedOrWatched=${page.videos.count { !it.isShort } - accountVideos.size} " +
                    "alreadyOnScreen=${previousIds.size} final=${videos.size}",
            )
            if (videos.isEmpty()) {
                shortsHead?.cancel()
                accountShortsRequest = null
                app.zaid.flow.utils.HomeFeedLog.fail("feed", "every video was filtered out")
                return false
            }
            val shorts = loadAccountShorts(homeShorts, exclusions, shortsHead)
            app.zaid.flow.utils.HomeFeedLog.d("feed", "shown: ${videos.size} videos, ${shorts.size} Shorts; first: " + videos.take(5).joinToString(" | ") { it.title.take(28) })

            usingAccountFeed = true
            accountHomeContinuation = pageContinuation
            _uiState.update {
                it.copy(
                    videos = videos,
                    shorts = shorts,
                    channelMemoryVideoIds = emptySet(),
                    isLoading = false,
                    isRefreshing = false,
                    hasMorePages = pageContinuation != null,
                    isFlowFeed = true,
                    lastRefreshTime = System.currentTimeMillis(),
                    error = null,
                )
            }
            HomeFeedCache.update(videos, shorts)
            HomeFeedCache.accountId = accountManager.activeId.value
            HomeFeedCache.continuation = pageContinuation
            persistentHomeFeedCache.saveLastFeed(videos)
            startLateAccountShorts(shortsHead)
            return true
        }

        /**
         * The account's home, tried a few times: right after launch the first request can fail while the
         * network or session is still coming up, and giving up then left the on-device mix on screen
         * until the viewer pulled to refresh.
         */
        private suspend fun fetchAccountHome(): AccountPage? {
            // Only a page YouTube confirmed as the signed-in account's is used: an unflagged page can be the
            // anonymous trending feed. The sources run in a fixed order, WEB, then MWEB, then the hidden
            // WebView (see AccountFeedRepository.firstHomePage).
            // The first Home request after the app starts can come back only half-personalised; the same
            // request answered normally once the session has been used. So the first one of the process is a
            // warm-up whose page is discarded, and the one that is shown follows it as a fresh load.
            var fresh = userRefreshPending
            userRefreshPending = false
            if (!sessionWarmedUp) {
                sessionWarmedUp = true
                runCatching { accountFeed.firstHomePage(includeWebView = false) }
                fresh = true
            }
            accountFeed.firstHomePage(fresh = fresh)?.let { absorbPosts(it); return it }
            // Right after launch the network or session can still be coming up: retry the cheap InnerTube
            // sources (WEB, then MWEB) without paying for another WebView load.
            repeat(ACCOUNT_HOME_ATTEMPTS - 1) { attempt ->
                kotlinx.coroutines.delay(700L * (attempt + 1))
                accountFeed.firstHomePage(includeWebView = false)?.let { absorbPosts(it); return it }
            }
            return null
        }

        /** Combines YouTube Home's own reels with the separate Shorts feed without delaying first paint for long. */
        private suspend fun loadAccountShorts(
            homeShorts: List<Video>,
            exclusions: FeedExclusions,
            shortsHead: kotlinx.coroutines.Deferred<List<Video>>?,
        ): List<Video> {
            if (shortsHead == null) return emptyList()
            val combined = ArrayList<Video>(homeShorts)
            withTimeoutOrNull(QUICK_SHORTS_WAIT_MS) { shortsHead.await() }?.let(combined::addAll)
            return combined.distinctBy { it.id }
                .filterNot(exclusions::hidesFromRecommendations)
                .filterWatched(watchedShortIds.value)
        }

        /** Merges a slower Shorts-feed response after Home is already visible; a reload cancels this job. */
        private fun startLateAccountShorts(shortsHead: kotlinx.coroutines.Deferred<List<Video>>?) {
            accountShortsJob?.cancel()
            if (shortsHead == null) return
            accountShortsJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    val late = runCatching { shortsHead.await() }.getOrDefault(emptyList())
                    if (late.isEmpty() || !playerPreferences.effectiveHomeShortsShelfEnabled.first()) return@launch
                    app.zaid.flow.utils.PlaybackDataGate.awaitNoVideo()
                    val exclusions = feedExclusions()
                    _uiState.update { state ->
                        val known = state.shorts.mapTo(HashSet()) { it.id }
                        val fresh = late.filterNot { it.id in known || exclusions.hidesFromRecommendations(it) }
                            .filterWatched(watchedShortIds.value)
                        if (fresh.isEmpty()) state else state.copy(shorts = (state.shorts + fresh).distinctBy { it.id })
                    }
                    HomeFeedCache.update(_uiState.value.videos, _uiState.value.shorts)
                    requestShortsTopUp()
                }
        }

        /** Reads and advances the account continuation under the lock; null when there is no further page. */
        private suspend fun nextAccountPage(): AccountPage? =
            accountPagingLock.withLock {
                val token = accountHomeContinuation ?: return@withLock null
                // Same rule as the first page: only a page YouTube flags as the account's is added. An unflagged
                // continuation can be the anonymous trending feed (the Diwali-style videos), so it is dropped.
                accountFeed.home(token)?.takeIf { it.loggedIn == true }?.also {
                    accountHomeContinuation = it.continuation
                    HomeFeedCache.continuation = it.continuation
                    absorbPosts(it)
                }
            }

        /** Joins a background-fetched account page: its videos append, its reels go to the shelf. */
        private suspend fun mergeAccountPage(page: AccountPage) {
            val exclusions = feedExclusions()
            val shelfEnabled = playerPreferences.effectiveHomeShortsShelfEnabled.first()
            val laterShorts = if (shelfEnabled) page.videos.filter { it.isShort } else emptyList()
            _uiState.update { state ->
                val existing = state.videos.mapTo(HashSet()) { it.id }
                val newVideos =
                    page.videos
                        .filterNot { it.isShort }
                        .filterWatched(watchedVideoIds.value)
                        .filterNot { it.id in existing || exclusions.hidesFromRecommendations(it) }
                state.copy(
                    videos = state.videos + newVideos,
                    shorts =
                        (state.shorts + laterShorts.filterNot(exclusions::hidesFromRecommendations))
                            .filterWatched(watchedShortIds.value)
                            .distinctBy { it.id },
                    hasMorePages = page.continuation != null,
                )
            }
            HomeFeedCache.update(_uiState.value.videos, _uiState.value.shorts)
        }

        /** The next page of the account's home feed; the continuation token replaces the graph and discovery lanes. */
        private suspend fun loadNextAccountPage(generation: Int): Boolean {
            if (accountHomeContinuation == null) {
                _uiState.update { it.copy(hasMorePages = false) }
                return false
            }
            val page = nextAccountPage() ?: return false
            // Reels on later pages used to be discarded; they join the shelf instead.
            val laterShorts = page.videos.filter { it.isShort }
            val shortsBefore = _uiState.value.shorts.size
            if (laterShorts.isNotEmpty() && playerPreferences.effectiveHomeShortsShelfEnabled.first()) {
                val exclusions = feedExclusions()
                _uiState.update { state ->
                    state.copy(
                        shorts =
                            (state.shorts + laterShorts.filterNot(exclusions::hidesFromRecommendations))
                                .filterWatched(watchedShortIds.value)
                                .distinctBy { it.id },
                    )
                }
            }
            val appended = appendLoadMorePage(page.videos.filterNot { it.isShort }, generation)
            if (page.continuation == null) _uiState.update { it.copy(hasMorePages = false) }
            HomeFeedCache.update(_uiState.value.videos, _uiState.value.shorts)
            return appended != null || _uiState.value.shorts.size > shortsBefore
        }

        /** Wave 2: the discovery queries wave 1 did not have time for, merged in after paint. */
        private fun startWave2Discovery(
            finalMix: List<Video>,
            userSubs: Set<String>,
            taste: FeedTasteProfile,
        ) {
            val wave2Queries = discoveryQueries.drop(currentQueryIndex)
            if (!accountFeed.isActive && wave2Queries.isNotEmpty()) {
                val wave2FinalMixIds = finalMix.map { it.id }.toHashSet()
                wave2Job =
                    viewModelScope.launch(PerformanceDispatcher.networkIO) wave2@{
                        try {
                            val wave2Raw =
                                wave2Queries
                                    .map { q ->
                                        async {
                                            q to (
                                                withTimeoutOrNull(6_000L) {
                                                    try {
                                                        repository.searchVideos(q).first
                                                    } catch (cancellation: CancellationException) {
                                                        throw cancellation
                                                    } catch (error: Exception) {
                                                        Log.d(TAG, "Wave 2 query failed for $q: ${error.message}")
                                                        emptyList()
                                                    }
                                                } ?: emptyList()
                                            )
                                        }
                                    }.awaitAll()

                            reportQueryNovelty(wave2Raw)

                            val wave2Watched = watchedVideoIds.value
                            val wave2Valid =
                                wave2Raw
                                    .flatMap { it.second }
                                    .filterValid()
                                    .filterWatched(wave2Watched)
                                    .filter { !wave2FinalMixIds.contains(it.id) }
                                    .filterNot(feedExclusions()::hidesFromRecommendations)
                            if (wave2Valid.isEmpty()) return@wave2

                            val wave2Ranked =
                                demoteByFit(FlowNeuroEngine.rank(wave2Valid, userSubs), taste)
                                    .take(15)

                            if (wave2Ranked.isNotEmpty()) {
                                var updatedSnapshot: List<Video>? = null
                                _uiState.update { state ->
                                    val currentIds = state.videos.map { it.id }.toHashSet()
                                    val uniqueNew =
                                        wave2Ranked
                                            .filterWatched(watchedVideoIds.value)
                                            .filter { !currentIds.contains(it.id) }
                                            .distinctBy { it.channelId }
                                    if (uniqueNew.isEmpty()) return@update state
                                    val updated = state.videos + uniqueNew
                                    updatedSnapshot = updated
                                    HomeFeedCache.update(updated, state.shorts)
                                    state.copy(videos = updated)
                                }
                                updatedSnapshot?.let { persistentHomeFeedCache.saveLastFeed(it) }
                                currentQueryIndex = discoveryQueries.size
                                Log.d(TAG, "Wave 2 merged ${wave2Ranked.size} extra candidates")
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Exception) {
                            Log.d(TAG, "Wave 2 failed: ${error.message}")
                        }
                    }
            }
        }

        /**
         * Reports per-query result novelty to the engine: a query whose results
         * are mostly videos already shown recently gets marked stale and skipped
         * by the next discovery-generation cycle.
         */
        private suspend fun reportQueryNovelty(pairs: List<Pair<String, List<Video>>>) {
            if (pairs.isEmpty()) return
            runCatching {
                val recentlyShown = FlowNeuroEngine.getRecentlyShownVideoIds(48L)
                if (recentlyShown.isEmpty()) return
                pairs.forEach { (query, queryResults) ->
                    if (queryResults.size >= 5) {
                        val novel = queryResults.count { it.id !in recentlyShown }
                        FlowNeuroEngine.reportQueryResultNovelty(
                            query,
                            novel.toDouble() / queryResults.size,
                        )
                    }
                }
            }
        }

        /** Cheapest load-more source: candidates already fetched and persisted by an earlier pass. */
        private suspend fun fillPageFromReserve(
            page: MutableList<Video>,
            channelCounts: MutableMap<String, Int>,
            pageIds: MutableSet<String>,
            now: Long,
        ): Int {
            val reserveRows =
                try {
                    persistentHomeFeedCache.loadReservePage(cacheFilters())
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    Log.d(TAG, "Reserve prefetch unavailable: ${error.message}")
                    emptyList()
                }
            reserveRows
                .filter { it.source == HomeFeedCacheRepository.SOURCE_RELATED }
                .mapTo(relatedPickIds) { it.video.id }
            val reserveVideos =
                reserveRows
                    .map { it.video }
                    .filterValid()
                    .filterRecentHomeSuggestion(now)
            val reserveAdded =
                addUniquePageVideos(
                    candidates = reserveVideos,
                    targetList = page,
                    channelCounts = channelCounts,
                    usedVideoIds = pageIds,
                    targetSize = MIN_PAGE_SIZE,
                )
            if (reserveAdded > 0) {
                runCatching {
                    persistentHomeFeedCache.consumeReserve(page.take(reserveAdded).map { it.id })
                }
            }
            return reserveAdded
        }

        /**
         * Digs related lanes from the widest seed universe — history, liked, playlists and the
         * feed videos on screen. Returns how many seeds were expanded.
         */
        private suspend fun fillPageFromRelatedGraph(
            page: MutableList<Video>,
            channelCounts: MutableMap<String, Int>,
            pageIds: MutableSet<String>,
            now: Long,
            userSubs: Set<String>,
            taste: FeedTasteProfile,
            brain: UserBrain,
        ): Int {
            val seedInputs = loadMoreSeedInputs()
            val seedIds = FlowNeuroEngine.selectRelatedSeeds(seedInputs, LOAD_MORE_GRAPH_SEEDS)
            if (seedIds.isEmpty()) return 0

            val graphFetch = feedSources.fetchRelatedGraph(seedInputs, seedIds, ::cacheFilters)
            val graphCandidates =
                graphFetch.candidates
                    .filterValidGraph()
                    .filterWatchedGraph(watchedVideoIds.value)
                    .filterRecentHomeSuggestionGraph(now)
            val graphMetadata = graphCandidates.associateBy { it.video.id }
            val graphRanked =
                demoteByFit(
                    applyGraphBoost(
                        FlowNeuroEngine.rank(graphCandidates.map { it.video }, userSubs),
                        graphMetadata,
                    ),
                    taste,
                )
            val graphStartIndex = page.size
            addUniquePageVideos(
                candidates = graphRanked,
                targetList = page,
                channelCounts = channelCounts,
                usedVideoIds = pageIds,
                targetSize = MIN_PAGE_SIZE,
            )
            page.drop(graphStartIndex).mapTo(relatedPickIds) { it.id }
            persistentHomeFeedCache.saveReserve(
                cacheRelatedCandidates(graphRanked, graphMetadata, pageIds),
            )
            if (page.size >= MIN_PAGE_SIZE) {
                val selectedGraphIds = page.drop(graphStartIndex).mapTo(HashSet()) { it.id }
                Log.d(
                    TAG,
                    buildRelatedLaneMetrics(
                        seedInputs = graphFetch.seedInputs,
                        seedIds = graphFetch.seedIds,
                        fetchedPerSeed = graphFetch.fetchedPerSeed,
                        mergedRelatedCandidates = graphFetch.candidates,
                        filteredRelatedCandidates = graphCandidates,
                        selectedSourceCounts = mapOf(FeedSource.RELATED to selectedGraphIds.size),
                        finalFeedCount = selectedGraphIds.size,
                        finalRelatedVideoIds = selectedGraphIds,
                        brain = brain,
                    ).toLogString(),
                )
            }
            return seedIds.size
        }

        private suspend fun loadNextPrefetchPage(generation: Int): Boolean {
            if (usingAccountFeed || accountFeed.isActive) return loadNextAccountPage(generation)
            try {
                val now = System.currentTimeMillis()
                val userSubs = subscriptionScope().boosted
                val brain = FlowNeuroEngine.getBrainSnapshot()
                val taste = feedTasteProfile(brain, FlowNeuroEngine.getPersona(brain))
                val currentIds =
                    _uiState.value.videos
                        .map { it.id }
                        .toHashSet()
                val page = mutableListOf<Video>()
                val channelCounts = HashMap<String, Int>()
                val pageIds = HashSet<String>(currentIds)

                fillPageFromChannelMemory(page, channelCounts, pageIds, userSubs, now)

                val reserveAdded = fillPageFromReserve(page, channelCounts, pageIds, now)
                if (page.size >= MIN_PAGE_SIZE) {
                    val appended = appendLoadMorePage(page, generation)
                    appended?.let { persistentHomeFeedCache.saveLastFeed(it) }
                    Log.d(TAG, "Load-more filled from reserve: +$reserveAdded")
                    return appended != null
                }

                val graphSeedCount = fillPageFromRelatedGraph(page, channelCounts, pageIds, now, userSubs, taste, brain)
                if (page.size >= MIN_PAGE_SIZE) {
                    val appended = appendLoadMorePage(page, generation)
                    appended?.let { persistentHomeFeedCache.saveLastFeed(it) }
                    Log.d(TAG, "Load-more filled from reserve/graph: reserve=$reserveAdded graphSeeds=$graphSeedCount")
                    return appended != null
                }

                if (currentQueryIndex >= discoveryQueries.size) {
                    discoveryQueries.addAll(FlowNeuroEngine.generateDiscoveryQueries())
                }

                val queryA = discoveryQueries.getOrNull(currentQueryIndex++)
                val queryB = discoveryQueries.getOrNull(currentQueryIndex++)

                val searchQueries = listOfNotNull(queryA, queryB)

                val rawVideos =
                    coroutineScope {
                        searchQueries
                            .map { query ->
                                async {
                                    withTimeoutOrNull(6_000L) {
                                        try {
                                            repository.searchVideos(query).first
                                        } catch (cancellation: CancellationException) {
                                            throw cancellation
                                        } catch (error: Exception) {
                                            Log.d(TAG, "Prefetch query failed for $query: ${error.message}")
                                            emptyList()
                                        }
                                    } ?: emptyList()
                                }
                            }.awaitAll()
                            .flatten()
                    }
                if (!homePrefetchQueue.isCurrent(generation)) return false

                // Extract shorts for shelf — rank through FlowNeuro
                val moreShorts =
                    rawVideos
                        .extractShorts()
                        .filterWatched(watchedShortIds.value)
                        .filterRecentHomeSuggestion(now)
                        .filterNot(feedExclusions()::hidesFromRecommendations)
                if (moreShorts.isNotEmpty() && playerPreferences.effectiveHomeShortsShelfEnabled.first()) {
                    val rankedMore =
                        FlowNeuroEngine
                            .rank(moreShorts, userSubs)
                            .recentlyShownLast { NeuroScoring.isRecentlySeen(brain.feedHistory[it], now) }
                    _uiState.update { state ->
                        state.copy(shorts = (state.shorts + rankedMore).distinctBy { it.id })
                    }
                }

                val newVideos =
                    rawVideos
                        .filterValid()
                        .filterWatched(watchedVideoIds.value)
                        .filterRecentHomeSuggestion(now)

                if (newVideos.isNotEmpty()) {
                    val rankedDiscovery = demoteByFit(FlowNeuroEngine.rank(newVideos, userSubs), taste)
                    addUniquePageVideos(
                        candidates = rankedDiscovery,
                        targetList = page,
                        channelCounts = channelCounts,
                        usedVideoIds = pageIds,
                        targetSize = MIN_PAGE_SIZE,
                    )
                    persistentHomeFeedCache.saveReserve(
                        cacheCandidates(FeedSource.DISCOVERY, rankedDiscovery, pageIds),
                    )
                }

                if (page.size < MIN_PAGE_SIZE && subsBacklog.isNotEmpty()) {
                    val exclusions = feedExclusions()
                    subsBacklog = subsBacklog.filterNot(exclusions::hidesFromRecommendations)
                    addUniquePageVideos(
                        candidates = subsBacklog,
                        targetList = page,
                        channelCounts = channelCounts,
                        usedVideoIds = pageIds,
                        targetSize = MIN_PAGE_SIZE,
                    )
                    subsBacklog = subsBacklog.filterNot { pageIds.contains(it.id) }
                }

                // Never run dry: when every other source thinned out, escalate with a
                // wider related pass — more seeds, drawn from the feed itself and saved
                // interests. The engine's seed cooldown keeps the lanes rotating, and
                // its scarcity fallback re-admits cooled seeds when the pool is thin.
                if (page.size < MIN_PAGE_SIZE) {
                    val fallbackInputs = loadMoreSeedInputs()
                    val fallbackSeeds =
                        FlowNeuroEngine.selectRelatedSeeds(fallbackInputs, LOAD_MORE_FALLBACK_SEEDS)
                    if (fallbackSeeds.isNotEmpty() && homePrefetchQueue.isCurrent(generation)) {
                        val fallbackFetch =
                            feedSources.fetchRelatedGraph(fallbackInputs, fallbackSeeds, ::cacheFilters)
                        val fallbackCandidates =
                            fallbackFetch.candidates
                                .filterValidGraph()
                                .filterWatchedGraph(watchedVideoIds.value)
                                .filterRecentHomeSuggestionGraph(now)
                        val fallbackMetadata = fallbackCandidates.associateBy { it.video.id }
                        val fallbackRanked =
                            demoteByFit(
                                applyGraphBoost(
                                    FlowNeuroEngine.rank(fallbackCandidates.map { it.video }, userSubs),
                                    fallbackMetadata,
                                ),
                                taste,
                            )
                        val fallbackStartIndex = page.size
                        addUniquePageVideos(
                            candidates = fallbackRanked,
                            targetList = page,
                            channelCounts = channelCounts,
                            usedVideoIds = pageIds,
                            targetSize = MIN_PAGE_SIZE,
                        )
                        page.drop(fallbackStartIndex).mapTo(relatedPickIds) { it.id }
                        persistentHomeFeedCache.saveReserve(
                            cacheRelatedCandidates(fallbackRanked, fallbackMetadata, pageIds),
                        )
                        Log.d(TAG, "Load-more fallback: ${fallbackSeeds.size} feed/saved seeds → page=${page.size}")
                    }
                }

                if (page.isNotEmpty()) {
                    val appended = appendLoadMorePage(page, generation)
                    appended?.let { persistentHomeFeedCache.saveLastFeed(it) }
                    return appended != null
                }
                return false
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                Log.d(TAG, "Home prefetch page failed: ${error.message}")
                return false
            }
        }

        private suspend fun appendLoadMorePage(
            page: List<Video>,
            generation: Int,
        ): List<Video>? {
            if (page.isEmpty() || !homePrefetchQueue.isCurrent(generation)) return null
            val exclusions = feedExclusions()
            var updatedSnapshot: List<Video>? = null
            var appendedPage = emptyList<Video>()
            _uiState.update { state ->
                if (!homePrefetchQueue.isCurrent(generation)) return@update state
                val existingVideoIds = state.videos.mapTo(HashSet()) { it.id }
                val account = usingAccountFeed || accountFeed.isActive
                appendedPage =
                    page
                        .filterWatched(watchedVideoIds.value)
                        .filterNot { it.id in existingVideoIds || exclusions.hidesFromRecommendations(it) }
                if (appendedPage.isEmpty()) return@update state
                val tailChannels = state.videos.takeLast(2).map { it.channelId }
                // The account's pages keep YouTube's own order; only the on-device mix is re-spaced.
                val updated =
                    state.videos +
                        if (account) appendedPage else spaceByChannel(appendedPage, seedRecent = tailChannels)
                updatedSnapshot = updated
                HomeFeedCache.update(updated, state.shorts)
                state.copy(
                    videos = updated,
                    hasMorePages = true,
                )
            }
            if (appendedPage.isEmpty()) return null
            return enrichVisibleChannelMetadata(appendedPage) ?: updatedSnapshot
        }

        private suspend fun enrichVisibleChannelMetadata(videos: List<Video>): List<Video>? {
            val enriched = repository.enrichMissingChannelMetadata(videos)
            if (enriched == videos) return null

            val originalById = videos.associateBy { it.id }
            val updates =
                enriched
                    .filter { enrichedVideo -> originalById[enrichedVideo.id] != enrichedVideo }
                    .associateBy { it.id }
            var updatedSnapshot: List<Video>? = null
            _uiState.update { state ->
                val updated =
                    state.videos.map { current ->
                        updates[current.id]?.let(current::withChannelMetadataFrom) ?: current
                    }
                if (updated == state.videos) return@update state
                updatedSnapshot = updated
                HomeFeedCache.update(updated, state.shorts)
                state.copy(videos = updated)
            }
            return updatedSnapshot
        }

        fun enrichChannelMetadataIfMissing(video: Video) {
            val videoId = video.id
            if (!video.needsChannelMetadata() || !channelMetadataEnrichmentInFlight.add(videoId)) return

            viewModelScope.launch(PerformanceDispatcher.networkIO) {
                try {
                    app.zaid.flow.utils.PlaybackDataGate.awaitNoVideo()
                    val enriched =
                        repository
                            .enrichMissingChannelMetadata(listOf(video), limit = 1)
                            .firstOrNull()
                            ?: return@launch
                    if (enriched == video) return@launch

                    _uiState.update { state ->
                        val updated =
                            state.videos.map { current ->
                                if (current.id != videoId) {
                                    current
                                } else {
                                    current.withChannelMetadataFrom(enriched)
                                }
                            }
                        if (updated == state.videos) {
                            state
                        } else {
                            HomeFeedCache.update(updated, state.shorts)
                            state.copy(videos = updated)
                        }
                    }
                } finally {
                    channelMetadataEnrichmentInFlight.remove(videoId)
                }
            }
        }

        /**
         * Nothing to fall back to: the trending kiosk this used to load is retired, and the charts
         * that replaced it belong on Explore, not mixed into the feed. The screen settles empty and
         * offers a refresh instead of filling itself with unrelated content.
         */
        private fun settleWithoutFeed() {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isRefreshing = false,
                    hasMorePages = false,
                    isFlowFeed = false,
                )
            }
        }

        /** The viewer's refresh. Replaces a running load; taps within a moment of each other count once (#1171). */
        fun refreshFeed() {
            // A load that is still running is replaced, not waited for: ignoring the tap made Reload do nothing
            // whenever a late background step kept the job alive. Taps closer than a moment apart are still one.
            val now = System.currentTimeMillis()
            if (now - lastUserRefreshAt < USER_REFRESH_DEBOUNCE_MS) return
            lastUserRefreshAt = now
            userRefreshPending = true
            reloadFeed()
        }

        @Volatile private var lastUserRefreshAt = 0L

        /** Set by the viewer's Reload: the next account fetch starts from a fresh session identity. */
        @Volatile private var userRefreshPending = false

        /** Starts over, replacing a load already running: a changed setting must apply to the next feed. */
        private fun reloadFeed() {
            resetHomePrefetch()
            wave2Job?.cancel()
            HomeFeedCache.clear()
            _uiState.update { it.copy(isRefreshing = true) }
            loadFlowFeed(forceRefresh = true)
        }

        /**
         * Tops the subscription store up from channel tabs after first paint, then adds what it found
         * below the cards on screen. One at a time; a reload cancels it, so a changed setting cannot be
         * undone by a late merge.
         */
        private fun startSubscriptionTopUp(
            userSubs: Set<String>,
            storedFeed: List<Video>,
        ) {
            if (accountFeed.isActive || userSubs.isEmpty() || subsTopUpJob?.isActive == true) return
            subsTopUpJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    val uploads =
                        try {
                            homeSubscriptionUploads.fetch(
                                subscriptions = subscriptionOwners(userSubs),
                                priorityChannelIds = storedFeed.channelsMissingLengths(System.currentTimeMillis()),
                            )
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Exception) {
                            Log.d(TAG, "Subscription top-up failed: ${error.message}")
                            emptyList()
                        }
                    if (uploads.isEmpty()) return@launch
                    // Passive channel profiling: upload titles teach the engine what each channel is about.
                    runCatching { FlowNeuroEngine.onChannelUploadsObserved(uploads) }
                    subscriptionFeedRepository.mergeChannelTabUploads(uploads)
                    mergeLateSubscriptions(uploads, userSubs)
                }
        }

        private suspend fun mergeLateSubscriptions(
            uploads: List<Video>,
            userSubs: Set<String>,
        ) {
            if (accountFeed.isActive) return // the account's Home is never topped up with on-device picks
            val exclusions = feedExclusions()
            val videos = uploads.filterNot(exclusions::hidesFromRecommendations)
            val onScreen = _uiState.value.videos.mapTo(HashSet()) { it.id }
            val candidates =
                videos
                    .filterValid()
                    .filterWatched(watchedVideoIds.value)
                    .filterNot { it.id in onScreen }
                    .groupBy { it.channelId }
                    .values
                    .flatMap { uploads -> uploads.sortedByDescending { it.timestamp }.take(LATE_SUBS_PER_CHANNEL) }
            val late =
                FlowNeuroEngine
                    .rank(candidates, userSubs)
                    .distinctBy { it.channelId }
                    .take(LATE_SUBS_MAX)
            var merged: List<Video>? = null
            var added = 0
            _uiState.update { state ->
                if (state.isLoading || state.videos.isEmpty()) return@update state
                val below = lastVisibleVideoIndex.coerceAtLeast(LATE_SUBS_MIN_INDEX)
                val updated = insertBelowViewport(state.videos, late.filterWatched(watchedVideoIds.value), below)
                if (updated.size == state.videos.size) return@update state
                added = updated.size - state.videos.size
                merged = updated
                HomeFeedCache.update(updated, state.shorts)
                state.copy(videos = updated)
            }
            merged?.let {
                persistentHomeFeedCache.saveLastFeed(it)
                Log.d(TAG, "Subscription top-up added $added uploads below the viewport")
            }
        }

        /**
         * Refreshes channel memory after first paint and slips new uploads in below the viewport,
         * within the lane's quota and one per channel.
         */
        private fun startChannelMemoryRefresh(userSubs: Set<String>) {
            if (accountFeed.isActive || channelMemoryJob?.isActive == true) return
            channelMemoryJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    val fresh =
                        try {
                            channelMemory.refresh()
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Exception) {
                            Log.d(TAG, "Channel memory refresh failed: ${error.message}")
                            emptyList()
                        }
                    if (fresh.isEmpty()) return@launch
                    val now = System.currentTimeMillis()
                    val brain = FlowNeuroEngine.getBrainSnapshot()
                    val exclusions = feedExclusions()
                    val ranked =
                        FlowNeuroEngine.rank(
                            fresh
                                .filterValid()
                                .filterWatched(watchedVideoIds.value)
                                .filterNot {
                                    exclusions.hidesFromRecommendations(it) ||
                                        NeuroScoring.isRecentlySeen(brain.feedHistory[it.id], now)
                                },
                            userSubs,
                        )
                    var added = 0
                    _uiState.update { state ->
                        if (state.isLoading || state.videos.isEmpty()) return@update state
                        val memoryOnScreen = state.videos.filter { it.id in state.channelMemoryVideoIds }
                        val late =
                            channelMemoryPicks(
                                ranked = ranked,
                                onScreenIds = state.videos.mapTo(HashSet()) { it.id },
                                onScreenMemoryChannels = memoryOnScreen.mapTo(HashSet()) { it.channelId },
                                room = channelMemoryQuota - memoryOnScreen.size,
                            )
                        val below = lastVisibleVideoIndex.coerceAtLeast(LATE_SUBS_MIN_INDEX)
                        val updated = insertBelowViewport(state.videos, late, below)
                        added = updated.size - state.videos.size
                        if (added == 0) return@update state
                        HomeFeedCache.update(updated, state.shorts)
                        state.copy(videos = updated, channelMemoryVideoIds = state.channelMemoryVideoIds + late.map { it.id })
                    }
                    if (added > 0) Log.d(TAG, "Channel memory added $added uploads below the viewport")
                }
        }

        /** One upload from a remembered channel per load-more page, so the lane outlives the first screen. */
        private suspend fun fillPageFromChannelMemory(
            page: MutableList<Video>,
            channelCounts: MutableMap<String, Int>,
            pageIds: MutableSet<String>,
            userSubs: Set<String>,
            now: Long,
        ) {
            val brain = FlowNeuroEngine.getBrainSnapshot()
            val exclusions = feedExclusions()
            val candidates =
                runCatching { channelMemory.storedUploads(now) }
                    .getOrDefault(emptyList())
                    .filterValid()
                    .filterWatched(watchedVideoIds.value)
                    .filterNot { exclusions.hidesFromRecommendations(it) || NeuroScoring.isRecentlySeen(brain.feedHistory[it.id], now) }
            if (candidates.isEmpty()) return
            val pick =
                channelMemoryPicks(
                    ranked = FlowNeuroEngine.rank(candidates, userSubs),
                    onScreenIds = pageIds,
                    onScreenMemoryChannels = page.mapTo(HashSet()) { it.channelId },
                    room = 1,
                ).firstOrNull() ?: return
            if (addUniqueVideo(pick, page, channelCounts, pageIds, maxPerChannel = 1)) {
                _uiState.update { it.copy(channelMemoryVideoIds = it.channelMemoryVideoIds + pick.id) }
            }
        }

        private suspend fun subscriptionOwners(channelIds: Set<String>): List<FeedItemOwner> =
            subscriptionRepository
                .getAllSubscriptions()
                .first()
                .filter { it.channelId in channelIds }
                .map { FeedItemOwner(id = it.channelId, name = it.channelName, avatarUrl = it.channelThumbnail) }

        fun retry() {
            resetHomePrefetch()
            wave2Job?.cancel()
            loadFlowFeed(forceRefresh = true)
        }

        private fun cacheCandidates(
            source: FeedSource,
            videos: List<Video>,
            excludedIds: Set<String> = emptySet(),
        ): List<CachedHomeVideo> =
            videos
                .asSequence()
                .filterNot { it.id in excludedIds }
                .distinctBy { it.id }
                .map { CachedHomeVideo(it, source.name) }
                .toList()

        private fun cacheRelatedCandidates(
            videos: List<Video>,
            metadata: Map<String, GraphCandidate>,
            excludedIds: Set<String> = emptySet(),
        ): List<CachedHomeVideo> =
            videos
                .asSequence()
                .filterNot { it.id in excludedIds }
                .distinctBy { it.id }
                .map { video ->
                    CachedHomeVideo(
                        video = video,
                        source = FeedSource.RELATED.name,
                        relatedSeedId = metadata[video.id]?.seedId,
                    )
                }.toList()

        private fun addUnique(
            video: Video?,
            targetList: MutableList<Video>,
            channelCounts: MutableMap<String, Int>,
            usedVideoIds: MutableSet<String>,
            maxPerChannel: Int = 2,
        ): Boolean = addUniqueVideo(video, targetList, channelCounts, usedVideoIds, maxPerChannel)

        /**
         * The load-more seed universe: saved interests (history, liked, playlists)
         * PLUS the feed itself — so paging can always dig another related lane and
         * the feed never runs dry. The engine's seed cooldown rotates them.
         */
        private suspend fun loadMoreSeedInputs(): List<GraphSeedInput> =
            (
                savedInterestSeedInputs(feedSources.gatherSavedSeedSources(), emptySet()) +
                    feedSeedInputs(_uiState.value.videos, System.currentTimeMillis(), FEED_SEED_POOL, relatedPickIds)
            ).distinctBy { it.id }

        /**
         * Enriches the feed with related neighbours of the videos the user saved/watched, on top of the
         * lane quotas. Runs after first paint so it never delays load; chosen seeds enter a cooldown.
         */
        private fun enrichFeedWithSavedInterest(
            userSubs: Set<String>,
            taste: FeedTasteProfile,
        ) {
            savedInterestJob?.cancel()
            if (accountFeed.isActive) return
            savedInterestJob =
                viewModelScope.launch(PerformanceDispatcher.networkIO) {
                    try {
                        val now = System.currentTimeMillis()
                        val seedInputs =
                            savedInterestSeedInputs(
                                feedSources.gatherSavedSeedSources(),
                                feedSources.activeSavedSeedCooldown(now),
                            )
                        val seeds =
                            FlowNeuroEngine.selectRelatedSeeds(
                                seedInputs,
                                MAX_SAVED_SEEDS,
                            )
                        if (seeds.isEmpty()) return@launch
                        feedSources.markSeedsUsed(seeds, now)

                        val exclusions = feedExclusions()
                        val relatedCandidates =
                            feedSources
                                .fetchRelatedGraphCandidates(seedInputs, seeds, ::cacheFilters)
                                .filterValidGraph()
                                .filterWatchedGraph(watchedVideoIds.value)
                                .filterRecentHomeSuggestionGraph(now)
                                .filterNot { exclusions.hidesFromRecommendations(it.video) }
                        if (relatedCandidates.isEmpty()) return@launch

                        val existing = _uiState.value.videos.mapTo(HashSet()) { it.id }
                        val relatedMetadata = relatedCandidates.associateBy { it.video.id }
                        val enriched =
                            demoteByFit(
                                applyGraphBoost(
                                    FlowNeuroEngine.rank(
                                        relatedCandidates
                                            .map { it.video }
                                            .filterNot { existing.contains(it.id) },
                                        userSubs,
                                    ),
                                    relatedMetadata,
                                ),
                                taste,
                            ).take(SAVED_RELATED_SLOTS)
                        if (enriched.isEmpty()) return@launch
                        enriched.mapTo(relatedPickIds) { it.id }

                        _uiState.update { state ->
                            val visibleEnriched = enriched.filterWatched(watchedVideoIds.value)
                            val tail = state.videos.takeLast(2).map { it.channelId }
                            val merged = state.videos + spaceByChannel(visibleEnriched, seedRecent = tail)
                            HomeFeedCache.update(merged, state.shorts)
                            state.copy(videos = merged)
                        }
                        Log.d(TAG, "Saved-interest enrichment: +${enriched.size} from ${seeds.size} seeds")
                    } catch (e: Exception) {
                        Log.d(TAG, "Saved-interest enrichment failed: ${e.message}")
                    }
                }
        }

        fun recordShelfImpressions(visibleIds: List<String>) {
            val knownIds = _uiState.value.shorts.mapTo(HashSet()) { it.id }
            val ids = feedImpressionIds(visibleIds, knownIds)
            if (ids.isEmpty()) return
            viewModelScope.launch { FlowNeuroEngine.recordFeedImpressions(ids) }
        }

        // Viewport impressions: count only items actually scrolled into view.
        fun recordImpressions(visibleKeys: List<String>) {
            if (visibleKeys.isEmpty()) return
            val knownIds = _uiState.value.videos.mapTo(HashSet()) { it.id }
            val ids = feedImpressionIds(visibleKeys, knownIds)
            if (ids.isEmpty()) return
            viewModelScope.launch { FlowNeuroEngine.recordFeedImpressions(ids) }
        }
    }
