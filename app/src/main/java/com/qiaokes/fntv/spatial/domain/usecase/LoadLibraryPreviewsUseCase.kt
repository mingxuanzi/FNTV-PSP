package com.qiaokes.fntv.spatial.domain.usecase

import com.qiaokes.fntv.spatial.domain.model.LibraryRow
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal fun List<MediaLibrary>.retainRows(previous: List<LibraryRow>): List<LibraryRow> {
    val byGuid = previous.associateBy { it.library.guid }
    return map { library -> byGuid[library.guid]?.copy(library = library) ?: LibraryRow(library) }
}

/** Fetch in parallel, publish ready prefixes in display order so shelves don't jump during a swipe. */
internal suspend fun loadPreviews(
    rows: List<LibraryRow>,
    fetch: suspend (MediaLibrary) -> List<MediaItem>,
    publish: (List<LibraryRow>) -> Unit,
) = coroutineScope {
    val pending = rows.take(8).map { row ->
        async {
            try {
                LibraryRow(row.library, fetch(row.library))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                row.copy(error = error.message ?: "加载失败")
            }
        }
    }
    val updated = rows.toMutableList()
    for ((index, job) in pending.withIndex()) {
        updated[index] = job.await()
        if (pending.getOrNull(index + 1)?.isCompleted != true) publish(updated.toList())
    }
}
