package com.qiaokes.fntv.spatial.domain.model

data class LibraryRow(
    val library: MediaLibrary,
    val items: List<MediaItem> = emptyList(),
    val error: String = "",
)
