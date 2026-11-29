package io.github.vrcmteam.vrcm.presentation.screens.activity

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vrcmteam.vrcm.core.shared.AccountSessionToken
import io.github.vrcmteam.vrcm.core.shared.SharedFlowCentre
import io.github.vrcmteam.vrcm.service.FriendActivityEvent
import io.github.vrcmteam.vrcm.service.FriendActivityEventType
import io.github.vrcmteam.vrcm.service.FriendActivityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class FriendActivityTimelineFilter(internal val eventTypes: Set<FriendActivityEventType>) {
    All(emptySet()),
    Presence(setOf(FriendActivityEventType.Online, FriendActivityEventType.Offline)),
    Location(setOf(FriendActivityEventType.LocationChanged)),
    Profile(setOf(FriendActivityEventType.StatusChanged, FriendActivityEventType.BioChanged,
        FriendActivityEventType.DisplayNameChanged)),
    Meetup(setOf(FriendActivityEventType.Met, FriendActivityEventType.Left)),
    // 首页按序号恢复已选分类，新增项放在末尾以保留现有选择。
    Avatar(setOf(FriendActivityEventType.AvatarChanged)),
    ;

    companion object {
        /**
         * Filters offered in the UI.
         *
         * Meetup ("相遇") is left out: it is VRCM's own construction from what it observed live
         * and VRCX has no such feed event, so offering it would promise history that does not
         * exist. It stays in the enum because the selected filter is persisted by ordinal.
         */
        val selectable: List<FriendActivityTimelineFilter>
            get() = entries.filter { it != Meetup }
    }
}

sealed interface FriendActivityTimelineState {
    data object Loading : FriendActivityTimelineState

    data class Content(
        val events: List<FriendActivityEvent>,
        val hasMore: Boolean,
        val isLoadingMore: Boolean = false,
        val loadMoreError: Boolean = false,
    ) : FriendActivityTimelineState

    data object Error : FriendActivityTimelineState
}

internal data class FriendActivityTimelineCursor(
    val occurredAtMillis: Long,
    val id: Long,
    /** The backend's third identity component; `id` repeats across feed tables without it. */
    val sourceRank: Long = 0L,
)

internal interface FriendActivityTimelineSource {
    val sessionTokens: Flow<AccountSessionToken?>

    fun observeHead(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        limit: Int,
    ): Flow<List<FriendActivityEvent>>

    fun observeBefore(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        cursor: FriendActivityTimelineCursor,
        limit: Int,
    ): Flow<List<FriendActivityEvent>>

    fun observeThrough(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        cursor: FriendActivityTimelineCursor,
        limit: Int,
    ): Flow<List<FriendActivityEvent>>
}

private class ServiceFriendActivityTimelineSource(
    private val service: FriendActivityService,
) : FriendActivityTimelineSource {
    override val sessionTokens = SharedFlowCentre.currentSession
        .map { it?.token }
        .distinctUntilChanged()

    override fun observeHead(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        limit: Int,
    ) = service.observeAllEvents(token = token, types = types, limit = limit)

    override fun observeBefore(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        cursor: FriendActivityTimelineCursor,
        limit: Int,
    ) = service.observeAllEventsBefore(
        token = token,
        types = types,
        beforeOccurredAtMillis = cursor.occurredAtMillis,
        beforeId = cursor.id,
        limit = limit,
    )

    override fun observeThrough(
        token: AccountSessionToken,
        types: Set<FriendActivityEventType>,
        cursor: FriendActivityTimelineCursor,
        limit: Int,
    ) = service.observeAllEventsThrough(
        token = token,
        types = types,
        oldestOccurredAtMillis = cursor.occurredAtMillis,
        oldestId = cursor.id,
        limit = limit,
    )
}

@OptIn(kotlinx.coroutines.FlowPreview::class)
class FriendActivityTimelineModel internal constructor(
    private val source: FriendActivityTimelineSource,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) : ViewModel() {
    // The timeline always comes from the core's read model (app__feed_rows_query). This device
    // cannot have recorded the history it is showing - it arrives through core-to-core sync - so
    // recomputing it from local observations would silently show an empty list on a fresh phone.
    constructor(service: FriendActivityService) : this(
        io.github.vrcmteam.vrcm.mobilecore.BackendFriendActivityTimelineSource(
            io.github.vrcmteam.vrcm.mobilecore.vrcxCoreClient()
        )
    )

    private val selectedFilter = MutableStateFlow(FriendActivityTimelineFilter.All)
    private val reloadRequest = MutableStateFlow(0L)
    private val _state = MutableStateFlow<FriendActivityTimelineState>(FriendActivityTimelineState.Loading)

    val filter = selectedFilter.asStateFlow()
    val state = _state.asStateFlow()

    private var generation = 0L
    private var activeToken: AccountSessionToken? = null
    private var oldestCursor: FriendActivityTimelineCursor? = null
    private var loadedRowCount = 0
    private var hasMore = false
    private var snapshotRevision = 0L
    private var snapshotJob: Job? = null
    private var loadMoreJob: Job? = null

    /** What the last load was for, so a background refresh can be told apart from a filter/account change. */
    private var lastToken: AccountSessionToken? = null
    private var lastFilter: FriendActivityTimelineFilter? = null

    init {
        require(pageSize > 0) { "pageSize must be positive" }
        // Push: the core announces every change to the projections this timeline is built from. Before
        // this, the only triggers were a session change, a filter change and the manual reload, so the
        // page showed whatever it had loaded when it was opened and never moved again.
        //
        // Debounced, and that is not cosmetic: the core emits friend projections every few seconds, and each
        // reload used to blank the list (`Loading`) and rebuild it. Rebuilding a `LazyColumn` that often, while
        // the user scrolls, crashed Compose Multiplatform on iOS inside `LazyListMeasuredItem` /
        // `CupertinoOverscrollEffect` (IllegalArgumentException, unhandled, SIGABRT). Coalescing a burst into
        // one reload keeps the list stable.
        viewModelScope.launch {
            SharedFlowCentre.coreEvents
                .filter { it.isActivityProjection() }
                .debounce(PUSH_DEBOUNCE_MS)
                .collect { name ->
                    println("[Feed] reload by core event: $name")
                    reloadRequest.value++
                }
        }
        // Floor under the push: a dropped event, a reconnect, or a projection that changed while the app
        // was backgrounded would otherwise leave the page stale until the user pulled it. The cost is one
        // paged query per minute against the core's local database, not a network request.
        viewModelScope.launch {
            while (isActive) {
                delay(REFRESH_INTERVAL_MS)
                if (activeToken != null) {
                    println("[Feed] periodic reload")
                    reloadRequest.value++
                }
            }
        }
        viewModelScope.launch {
            combine(source.sessionTokens, selectedFilter, reloadRequest) { token, filter, _ ->
                token to filter
            }.collectLatest { (token, filter) ->
                val currentGeneration = ++generation
                activeToken = token
                oldestCursor = null
                loadedRowCount = 0
                hasMore = false
                snapshotRevision++
                snapshotJob?.cancel()
                loadMoreJob?.cancel()
                if (token == null) {
                    _state.value = FriendActivityTimelineState.Content(emptyList(), hasMore = false)
                    lastToken = null
                    lastFilter = filter
                    return@collectLatest
                }

                // Only the first load (or a different account/filter) may blank the list. A background refresh
                // keeps the current rows on screen and swaps them when the new page arrives: blanking is what
                // made the iOS list rebuild every few seconds, and it also looked like the page was reloading
                // for no reason.
                val isContextChange = token != lastToken || filter != lastFilter
                lastToken = token
                lastFilter = filter
                if (isContextChange || _state.value !is FriendActivityTimelineState.Content) {
                    _state.value = FriendActivityTimelineState.Loading
                }
                var emittedContent = false
                try {
                    source.observeHead(token, filter.eventTypes, pageSize + 1).first { page ->
                        if (!isCurrent(currentGeneration, token, filter)) return@first false
                        emittedContent = true
                        if (page.isEmpty()) {
                            _state.value = FriendActivityTimelineState.Content(emptyList(), hasMore = false)
                            return@first false
                        }

                        val loaded = page.take(pageSize)
                        loadedRowCount = loaded.size
                        oldestCursor = loaded.last().toCursor()
                        hasMore = page.size > pageSize
                        _state.value = FriendActivityTimelineState.Content(
                            events = loaded.normalizeActivityEvents(),
                            hasMore = hasMore,
                        )
                        observeLoadedSnapshot(currentGeneration, token, filter)
                        true
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    if (isCurrent(currentGeneration, token, filter) && !emittedContent) {
                        _state.value = FriendActivityTimelineState.Error
                    }
                }
            }
        }
    }

    fun selectFilter(filter: FriendActivityTimelineFilter) {
        if (selectedFilter.value != filter) selectedFilter.value = filter
    }

    fun retry() {
        reloadRequest.value++
    }

    fun loadMore() {
        val content = _state.value as? FriendActivityTimelineState.Content ?: return
        val cursor = oldestCursor ?: return
        val token = activeToken ?: return
        val currentFilter = selectedFilter.value
        val currentGeneration = generation
        if (!content.hasMore || content.isLoadingMore || content.loadMoreError) return

        _state.value = content.copy(isLoadingMore = true, loadMoreError = false)
        loadMoreJob = viewModelScope.launch {
            try {
                val page = source.observeBefore(
                    token = token,
                    types = currentFilter.eventTypes,
                    cursor = cursor,
                    limit = pageSize + 1,
                ).first()
                if (!isCurrent(currentGeneration, token, currentFilter)) return@launch
                val loaded = page.take(pageSize)
                if (loaded.isEmpty()) {
                    val latest = _state.value as? FriendActivityTimelineState.Content ?: return@launch
                    if (cursor == oldestCursor) hasMore = false
                    _state.value = latest.copy(
                        hasMore = hasMore,
                        isLoadingMore = false,
                        loadMoreError = false,
                    )
                } else {
                    hasMore = page.size > pageSize
                    loadedRowCount += loaded.size
                    oldestCursor = loaded.last().toCursor()
                    observeLoadedSnapshot(
                        currentGeneration,
                        token,
                        currentFilter,
                        completesLoadMore = true,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                if (isCurrent(currentGeneration, token, currentFilter)) {
                    val latest = _state.value as? FriendActivityTimelineState.Content ?: return@launch
                    _state.value = latest.copy(isLoadingMore = false, loadMoreError = true)
                }
            }
        }
    }

    fun retryLoadMore() {
        val content = _state.value as? FriendActivityTimelineState.Content ?: return
        if (!content.loadMoreError) return
        _state.value = content.copy(loadMoreError = false)
        loadMore()
    }

    private fun observeLoadedSnapshot(
        currentGeneration: Long,
        token: AccountSessionToken,
        filter: FriendActivityTimelineFilter,
        completesLoadMore: Boolean = false,
    ) {
        val cursor = oldestCursor ?: return
        val visibleRowLimit = loadedRowCount
        if (visibleRowLimit <= 0) return
        val currentSnapshotRevision = ++snapshotRevision
        snapshotJob?.cancel()
        snapshotJob = viewModelScope.launch {
            var firstSnapshot = true
            try {
                // The extra raw row detects a head insertion that displaced the loaded tail before deduplication.
                source.observeThrough(
                    token = token,
                    types = filter.eventTypes,
                    cursor = cursor,
                    limit = visibleRowLimit + 1,
                ).collect { snapshot ->
                    if (!isCurrent(currentGeneration, token, filter) ||
                        currentSnapshotRevision != snapshotRevision
                    ) {
                        return@collect
                    }
                    val visibleRows = snapshot.take(visibleRowLimit)
                    val current = _state.value as? FriendActivityTimelineState.Content
                    if (snapshot.isEmpty()) hasMore = false
                    if (snapshot.size > visibleRowLimit) hasMore = true
                    oldestCursor = visibleRows.lastOrNull()?.toCursor()
                    _state.value = FriendActivityTimelineState.Content(
                        events = visibleRows.normalizeActivityEvents(),
                        hasMore = hasMore,
                        isLoadingMore = if (completesLoadMore && firstSnapshot) false else {
                            current?.isLoadingMore == true
                        },
                        loadMoreError = current?.loadMoreError == true,
                    )
                    firstSnapshot = false
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                if (completesLoadMore && isCurrent(currentGeneration, token, filter)) {
                    val current = _state.value as? FriendActivityTimelineState.Content ?: return@launch
                    _state.value = current.copy(isLoadingMore = false, loadMoreError = true)
                }
            }
        }
    }

    private fun isCurrent(
        expectedGeneration: Long,
        expectedToken: AccountSessionToken,
        expectedFilter: FriendActivityTimelineFilter,
    ): Boolean = generation == expectedGeneration &&
        activeToken == expectedToken &&
        selectedFilter.value == expectedFilter

    private companion object {
        const val DEFAULT_PAGE_SIZE = 50
    }
}

private fun FriendActivityEvent.toCursor() = FriendActivityTimelineCursor(
    occurredAtMillis = occurredAtMillis,
    id = id,
    sourceRank = sourceRank,
)

private data class FriendActivityEventIdentity(
    val friendUserId: String,
    val type: FriendActivityEventType,
    val occurredAtMillis: Long,
    val previousValue: String?,
    val currentValue: String?,
    val worldId: String?,
    val accessType: String?,
)

internal fun Iterable<FriendActivityEvent>.normalizeActivityEvents(): List<FriendActivityEvent> =
    sortedWith(
        // Same key order the backend pages by: newest first, then (source_rank, row_id) as the tiebreaker.
        // Sorting on `id` alone gave rows from different feed tables an arbitrary order inside one timestamp.
        compareByDescending<FriendActivityEvent>(FriendActivityEvent::occurredAtMillis)
            .thenByDescending(FriendActivityEvent::sourceRank)
            .thenByDescending(FriendActivityEvent::id)
    ).distinctBy { event ->
        FriendActivityEventIdentity(
            friendUserId = event.friendUserId,
            type = event.type,
            occurredAtMillis = event.occurredAtMillis,
            previousValue = event.previousValue,
            currentValue = event.currentValue,
            worldId = event.worldId,
            accessType = event.accessType?.name,
        )
    }

internal fun List<FriendActivityEvent>.deduplicateActivityEvents(): List<FriendActivityEvent> =
    normalizeActivityEvents()

/** 保底轮询间隔：核心推送之外的「有没有变化」兜底，一分钟一次本地库查询。 */
private const val REFRESH_INTERVAL_MS = 60_000L

/** Burst coalescing for push-driven reloads; the core emits friend projections every few seconds. */
private const val PUSH_DEBOUNCE_MS = 1_000L

/**
 * 这些核心事件意味着动态时间线可能变了。
 *
 * 只匹配 projection / 好友 / 收藏相关的推送，不匹配 `syncStatusChanged`、`vrcStatus` 这类事件 -
 * 同步状态几秒一次的变化会把页面刷成一直在转圈。
 */
private fun String.isActivityProjection(): Boolean = when (this) {
    "realtimeProjectionSync",
    "realtimeFriendProjection",
    "realtimeUserProjection",
    "realtimeCurrentUserProjection",
    "favoritesChanged" -> true
    else -> false
}
