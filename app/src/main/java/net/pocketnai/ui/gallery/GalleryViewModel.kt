package net.pocketnai.ui.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import net.pocketnai.data.repo.FavoriteImageRepository
import net.pocketnai.data.repo.GenerationRepository
import net.pocketnai.domain.model.GalleryFilter
import net.pocketnai.domain.model.GalleryItem
import net.pocketnai.domain.model.GallerySearch
import net.pocketnai.domain.model.GenerationMode
import net.pocketnai.domain.model.GenerationStatus
import net.pocketnai.domain.model.GenerationSummary

/**
 * 瀑布流画廊状态。
 *
 * 删除采用规划书 4.4 的两步语义：先标记删除（界面立刻消失、可撤销），
 * 撤销窗口结束后才真正清理文件与数据库记录。
 *
 * 普通翻页沿用游标，数据库失效后从头重新建立窗口。收藏状态单独合并。
 */
class GalleryViewModel(
    private val repository: GenerationRepository,
    private val favorites: FavoriteImageRepository,
) : ViewModel() {

    private val _filter = MutableStateFlow(GalleryFilter.None)

    /** 当前筛选条件。界面用它决定筛选控件的高亮状态与"无结果"的措辞。 */
    val filter: StateFlow<GalleryFilter> = _filter.asStateFlow()
    private val limit = MutableStateFlow(120)
    internal fun observePage(filter: GalleryFilter, limit: Int) =
        observePages(filter, kotlinx.coroutines.flow.flowOf(limit))

    internal fun observePages(filter: GalleryFilter, limits: kotlinx.coroutines.flow.Flow<Int>) = combine(
        repository.observeGalleryPages(filter, limits),
        favorites.observeFavoriteIds(),
    ) { page, ids -> page.copy(items = page.items.map {
        val favorite = it.imageId in ids
        if (favorite == it.favorite) it else it.copy(favorite = favorite)
    }) }
        .flowOn(Dispatchers.Default)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val filteredPage = _filter
        .flatMapLatest { filter -> observePages(filter, limit) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), null)
    val hasMore = filteredPage.filterNotNull().map { it.hasMore }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), false)
    fun loadMore() {
        val p = filteredPage.value ?: return
        if (p.hasMore && p.limit == limit.value && p.filter == _filter.value) limit.value = (limit.value + 120).coerceAtMost(Int.MAX_VALUE - 1)
    }
    /** 保留深页选图时，按该图在新筛选中的实际序号一次扩窗。 */
    internal fun includeIndex(filter: GalleryFilter, index: Int) {
        if (filter == _filter.value && index >= limit.value) limit.value = index + 1
    }
    suspend fun fullOrder() = repository.galleryOrder(_filter.value)

    val items: StateFlow<List<GalleryItem>> = filteredPage.filterNotNull().map { it.items }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), emptyList())

    internal val motionSlots = GalleryMotionSlots()

    /** Includes finished jobs so a visible placeholder survives until its image is decoded. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val generations: StateFlow<List<GenerationSummary>> = limit.flatMapLatest { repository.observeRecentGenerations(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), emptyList())

    private val _undoImageIds = MutableStateFlow<Set<String>>(emptySet())
    val undoImageIds: StateFlow<Set<String>> = _undoImageIds.asStateFlow()

    /** 旧提示只读取数量或非空状态。这里的值均为图片 ID。 */
    val undoGenerationIds: StateFlow<Set<String>> = undoImageIds
    val undoGenerationId: StateFlow<String?> = undoImageIds
        .map { it.firstOrNull() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
            initialValue = null,
        )

    // ---- 多选模式 ----

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _selectedImageIds = MutableStateFlow<Set<String>>(emptySet())
    private var limitBeforeSelection = 120
    val selectedImageIds: StateFlow<Set<String>> = _selectedImageIds.asStateFlow()

    fun enterSelectionMode(initialSelectedId: String? = null) {
        if (!_isSelectionMode.value) limitBeforeSelection = limit.value
        limit.value = Int.MAX_VALUE
        _isSelectionMode.value = true
        _selectedImageIds.value = if (initialSelectedId != null) setOf(initialSelectedId) else emptySet()
    }

    fun exitSelectionMode() {
        _isSelectionMode.value = false
        _selectedImageIds.value = emptySet()
        limit.value = limitBeforeSelection
    }

    fun toggleSelect(imageId: String) {
        _selectedImageIds.update { current ->
            if (imageId in current) current - imageId else current + imageId
        }
    }

    /** 连续滑动涂选：以起按锚点决定本次拖拽是“批量勾选”还是“批量取消”，回滑时自动还原区间外状态。 */
    fun applyDragSelection(
        anchorIndex: Int,
        currentIndex: Int,
        orderedIds: List<String>,
        baseSelection: Set<String>,
        selectTarget: Boolean,
    ) {
        if (orderedIds.isEmpty()) return
        val from = minOf(anchorIndex, currentIndex).coerceIn(0, orderedIds.lastIndex)
        val to = maxOf(anchorIndex, currentIndex).coerceIn(0, orderedIds.lastIndex)
        val rangeSet = orderedIds.subList(from, to + 1).toSet()
        _selectedImageIds.value = if (selectTarget) {
            baseSelection + rangeSet
        } else {
            baseSelection - rangeSet
        }
    }

    fun selectAll(imageIds: Collection<String>) {
        _selectedImageIds.value = imageIds.toSet()
    }
    fun selectAllMatching() {
        viewModelScope.launch { _selectedImageIds.value = repository.galleryOrder(_filter.value).toSet() }
    }

    fun deselectAll() {
        _selectedImageIds.value = emptySet()
    }

    fun batchToggleFavorite() {
        val selectedIds = _selectedImageIds.value
        val filter = _filter.value
        viewModelScope.launch {
            val targets = repository.selectedTargets(filter, selectedIds).map { it.imageId }
            val favoriteIds = favorites.observeFavoriteIds().first()
            val targetFavoriteState = !targets.all { it in favoriteIds }
            favorites.setFavorites(targets, targetFavoriteState)
        }
    }

    fun batchDelete() {
        val selectedIds = _selectedImageIds.value
        val filter = _filter.value
        exitSelectionMode()
        viewModelScope.launch {
            val targets = repository.selectedTargets(filter, selectedIds)
            deleteImages(targets.map { it.imageId }.toSet())
        }
    }

    private var purgeJob: Job? = null

    // ---- 筛选 ----

    fun onQueryChange(query: String) { limit.value = 120; _filter.update { it.copy(query = query) } }

    /** 空集合表示全部模型，集合内按 OR 匹配。 */
    fun onModelsChange(modelApiIds: Set<String>) { limit.value = 120; _filter.update { it.copy(modelApiIds = modelApiIds) } }

    /** [mode] 为 null 表示"全部模式"。 */
    fun onModeChange(mode: GenerationMode?) { limit.value = 120; _filter.update { it.copy(mode = mode) } }

    fun onFavoritesOnlyChange(enabled: Boolean) =
        _filter.update { limit.value = 120; it.copy(favoritesOnly = enabled) }

    fun clearFilter() {
        limit.value = 120
        _filter.value = GalleryFilter.None
    }

    // ---- 收藏 ----

    /**
     * 切换收藏状态。
     *
     * 由界面传入当前状态而不是在仓库里再查一次：画廊里那张卡片的状态就是用户
     * 刚看到的那个，拿它取反不会出现"界面说没收藏、数据库说收藏了"的错位。
     */
    fun toggleFavorite(item: GalleryItem) {
        viewModelScope.launch {
            favorites.setFavorite(item.imageId, favorite = !item.favorite)
        }
    }

    // ---- 删除 ----

    fun deleteImage(imageId: String) {
        viewModelScope.launch { deleteImages(setOf(imageId)) }
    }

    /** 旧调用只传批次 ID。多图批次无法推断点击的是哪张，不能代选。 */
    fun deleteGeneration(generationId: String) {
        viewModelScope.launch {
            val imageId = repository.singleLiveImageId(generationId) ?: return@launch
            deleteImages(setOf(imageId))
        }
    }

    private suspend fun deleteImages(imageIds: Set<String>) {
        if (imageIds.isEmpty()) return
        purgeJob?.cancel()
        repository.setImagesDeleted(imageIds, true)
        _undoImageIds.update { it + imageIds }
        purgeJob?.cancel()
        purgeJob = viewModelScope.launch {
            delay(UNDO_WINDOW_MS)
            clearUndo()
        }
    }

    private fun takeUndo(): Set<String> {
        purgeJob?.cancel()
        purgeJob = null
        val ids = _undoImageIds.value
        _undoImageIds.value = emptySet()
        return ids
    }

    fun undoDelete() {
        val ids = takeUndo()
        if (ids.isNotEmpty()) viewModelScope.launch { repository.setImagesDeleted(ids, false) }
    }

    fun clearUndo() {
        val ids = takeUndo()
        if (ids.isNotEmpty()) viewModelScope.launch { repository.purgeDeleted(ids) }
    }

    private companion object {
        const val UNDO_WINDOW_MS = 5_000L
        const val SUBSCRIPTION_TIMEOUT_MS = 5_000L
    }
}
