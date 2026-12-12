package com.qiaokes.fntv.spatial.data.remote

/** Private request headers stay separate from stream URLs. */
data class StreamTarget(
    val url: String,
    val headers: Map<String, String>,
    val isCloudDirect: Boolean,
    val cloudType: Int,
    val fileName: String,
)
