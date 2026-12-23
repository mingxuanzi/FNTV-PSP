package com.qiaokes.fntv.spatial.data.remote

import android.util.Base64
import android.util.Log
import com.qiaokes.fntv.spatial.domain.model.AdminMediaLibrary
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.AuthorizedDir
import com.qiaokes.fntv.spatial.domain.model.CloudStorageInfo
import com.qiaokes.fntv.spatial.domain.model.DefaultMediaPermission
import com.qiaokes.fntv.spatial.domain.model.DirectLink
import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.GpuInfo
import com.qiaokes.fntv.spatial.domain.model.ItemListPage
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaLibrary
import com.qiaokes.fntv.spatial.domain.model.MediaServerInfo
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.MediaUserInfo
import com.qiaokes.fntv.spatial.domain.model.PlayInfo
import com.qiaokes.fntv.spatial.domain.model.TaskScheduleItem
import com.qiaokes.fntv.spatial.domain.model.PlayListItem
import com.qiaokes.fntv.spatial.domain.model.Season
import com.qiaokes.fntv.spatial.domain.model.StreamFileInfo
import com.qiaokes.fntv.spatial.domain.model.StreamInfo
import com.qiaokes.fntv.spatial.domain.model.StreamQuality
import com.qiaokes.fntv.spatial.domain.model.SubtitleTrack
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleTextDecoder
import java.nio.charset.Charset
import com.qiaokes.fntv.spatial.domain.model.VideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class LoginResult(
    val success: Boolean,
    val baseUrl: String,
    val token: String = "",
    val serverName: String = "",
    val error: String = "",
)

data class PlayLinkOutcome(
    val playLink: String? = null,
    val code: Int = 0,
    val message: String = "",
)

data class StreamTarget(
    val url: String,
    val headers: Map<String, String>,
    val isCloudDirect: Boolean,
    val cloudType: Int,
    val fileName: String,
    val isHls: Boolean = false,
) {
    val isHlsStream: Boolean
        get() = isHls || url.contains(".m3u8", ignoreCase = true)
}

data class PasswordChangeOutcome(
    val success: Boolean,
    val token: String = "",
    val message: String = "",
)

data class TaskScheduleOutcome(
    val success: Boolean,
    val items: List<TaskScheduleItem> = emptyList(),
    val message: String = "",
)

data class TaskScheduleSettingOutcome(
    val success: Boolean,
    val enabled: Boolean = false,
    val message: String = "",
)

data class MediaUsersOutcome(
    val success: Boolean,
    val users: List<MediaUserInfo> = emptyList(),
    val message: String = "",
)

data class DefaultPermissionOutcome(
    val success: Boolean,
    val permission: DefaultMediaPermission? = null,
    val message: String = "",
)

data class AdminLibrariesOutcome(
    val success: Boolean,
    val libraries: List<AdminMediaLibrary> = emptyList(),
    val message: String = "",
)

data class AdminLibraryOutcome(
    val success: Boolean,
    val library: AdminMediaLibrary? = null,
    val message: String = "",
)

data class AuthorizedDirsOutcome(
    val success: Boolean,
    val isFnOS: Boolean = true,
    val dirs: List<AuthorizedDir> = emptyList(),
    val message: String = "",
)

data class ServerInfoOutcome(
    val success: Boolean,
    val info: MediaServerInfo? = null,
    val gpus: List<GpuInfo> = emptyList(),
    val message: String = "",
)

data class ApiActionResult(
    val success: Boolean,
    val message: String = "",
    val code: Int = 0,
)

class FntvApi(
    private val http: FntvHttp,
    private val baseUrl: String,
    private val token: String = "",
    private val accessCookie: String = "",
    private val isFnConnect: Boolean = false,
    private val trustAll: Boolean = false,
) {
    val normalizedBaseUrl: String = baseUrl.trimEnd('/')
    val currentToken: String = token

    fun withSession(newBaseUrl: String, newToken: String, newAccessCookie: String = accessCookie): FntvApi {
        return FntvApi(
            http = http,
            baseUrl = newBaseUrl,
            token = newToken,
            accessCookie = newAccessCookie,
            isFnConnect = isFnConnect,
            trustAll = trustAll,
        )
    }

    suspend fun login(username: String, password: String): LoginResult {
        val v1Body = JSONObject()
            .put("app_name", "trimemedia-web")
            .put("username", username)
            .put("password", password)
        val v1 = call("/v/api/v1/login", "POST", body = v1Body, allowApiRedirect = true)
        if (v1.success) {
            val data = v1.obj()
            val newToken = data?.str("token").orEmpty()
            if (newToken.isNotBlank()) {
                return LoginResult(true, v1.baseUrl.ifBlank { normalizedBaseUrl }, newToken)
            }
        }

        // Newer media servers accept a SHA-256 password on the v2 endpoint.
        val v2Body = JSONObject()
            .put("app_name", "trimemedia-web")
            .put("username", username)
            .put("password", FntvHttp.sha256(password))
        val v2 = call("/v/api/v2/user/loginByPassword", "POST", body = v2Body, allowApiRedirect = true)
        if (v2.success) {
            val data = v2.obj()
            val newToken = data?.str("token").orEmpty()
            if (newToken.isNotBlank()) {
                return LoginResult(true, v2.baseUrl.ifBlank { normalizedBaseUrl }, newToken)
            }
        }

        val message = when {
            v1.tokenInvalid || v2.tokenInvalid -> "账号或密码错误"
            v1.message.isNotBlank() -> v1.message
            v2.message.isNotBlank() -> v2.message
            else -> "登录失败"
        }
        return LoginResult(false, normalizedBaseUrl, error = message)
    }

    suspend fun getSysConfig(): JSONObject? {
        return call("/v/api/v1/sys/config", "GET").takeIf { it.success }?.obj()
    }

    /** Exchanges a FN Connect OAuth authorization code for a media token. */
    suspend fun auth(code: String): String? {
        val response = call(
            "/v/api/v1/auth",
            "POST",
            body = JSONObject().put("source", "Trim-NAS").put("code", code),
        )
        return response.obj()?.str("token")?.takeIf { it.isNotBlank() }
    }

    suspend fun getUserInfo(): ApiEnvelope = call("/v/api/v1/user/info", "GET")

    /** Changes the media account password; v2 hashes the password like login. */
    suspend fun changePassword(newPassword: String): PasswordChangeOutcome {
        val v1 = call(
            "/v/api/v1/user/passwd",
            "POST",
            body = JSONObject().put("password", newPassword),
        )
        if (v1.success) {
            return PasswordChangeOutcome(success = true, token = extractPasswordToken(v1))
        }
        val v2 = call(
            "/v/api/v2/user/passwd",
            "POST",
            body = JSONObject().put("password", FntvHttp.sha256(newPassword)),
        )
        if (v2.success) {
            return PasswordChangeOutcome(success = true, token = extractPasswordToken(v2))
        }
        return PasswordChangeOutcome(
            success = false,
            message = v2.message.ifBlank { v1.message }.ifBlank { "修改密码失败" },
        )
    }

    private fun extractPasswordToken(envelope: ApiEnvelope): String =
        envelope.string()?.takeIf { it.isNotBlank() }
            ?: envelope.obj()?.str("token")?.takeIf { it.isNotBlank() }
            ?: ""

    suspend fun getMediaUsersOutcome(): MediaUsersOutcome {
        val response = call("/v/api/v1/manager/user/list", "GET")
        if (!response.success) {
            return MediaUsersOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取用户列表" },
            )
        }
        val array = response.array()
            ?: response.obj()?.arr("list")
            ?: response.obj()?.arr("users")
        return MediaUsersOutcome(
            success = true,
            users = array?.let(::parseMediaUserList).orEmpty(),
        )
    }

    suspend fun getMediaUsers(): List<MediaUserInfo> = getMediaUsersOutcome().users

    suspend fun createMediaUser(
        username: String,
        password: String,
        mediaPermission: Int,
        mediaDbGuids: List<String>,
    ): ApiActionResult {
        val body = JSONObject()
            .put("username", username.trim())
            .put("password", password)
            .put("is_admin", 0)
            .put("media_permission", mediaPermission)
            .put("mediadb_list", JSONArray(mediaDbGuids))
        val v1 = call("/v/api/v1/manager/user/create", "PUT", body = body)
        if (v1.success) return ApiActionResult(true)
        if (isUnsupportedEndpoint(v1)) {
            val v2Body = JSONObject(body.toString()).put("password", FntvHttp.sha256(password))
            val v2 = call("/v/api/v2/manager/user/create", "PUT", body = v2Body)
            if (v2.success) return ApiActionResult(true)
            if (!isUnsupportedEndpoint(v2)) {
                return ApiActionResult(false, v2.message.ifBlank { "新增用户失败" }, v2.code)
            }
        }
        return ApiActionResult(false, v1.message.ifBlank { "新增用户失败" }, v1.code)
    }

    suspend fun updateMediaUser(
        guid: String,
        username: String,
        password: String,
        mediaPermission: Int,
        mediaDbGuids: List<String>,
    ): ApiActionResult {
        val body = JSONObject()
            .put("guid", guid)
            .put("username", username.trim())
            .put("is_admin", 0)
            .put("media_permission", mediaPermission)
            .put("mediadb_list", JSONArray(mediaDbGuids))
        if (password.isNotBlank()) body.put("password", password)
        val v1 = call("/v/api/v1/manager/user/$guid", "POST", body = body)
        if (v1.success) return ApiActionResult(true)
        if (isUnsupportedEndpoint(v1)) {
            val v2Body = JSONObject(body.toString())
            if (password.isNotBlank()) v2Body.put("password", FntvHttp.sha256(password))
            val v2 = call("/v/api/v2/manager/user/$guid", "POST", body = v2Body)
            if (v2.success) return ApiActionResult(true)
            if (!isUnsupportedEndpoint(v2)) {
                return ApiActionResult(false, v2.message.ifBlank { "更新用户失败" }, v2.code)
            }
        }
        return ApiActionResult(false, v1.message.ifBlank { "更新用户失败" }, v1.code)
    }

    suspend fun deleteMediaUser(guid: String): ApiActionResult {
        val response = call(
            "/v/api/v1/manager/user/$guid",
            "DELETE",
            body = JSONObject().put("guid", guid),
        )
        return response.toActionResult("删除用户失败")
    }

    suspend fun unlockMediaUser(guid: String): ApiActionResult {
        val response = call(
            "/v/api/v1/manager/user/unlock",
            "POST",
            body = JSONObject().put("guid", guid),
        )
        return response.toActionResult("解除封禁失败")
    }

    suspend fun getDefaultUserPermissionOutcome(): DefaultPermissionOutcome {
        val response = call("/v/api/v1/manager/template/permission", "GET")
        if (!response.success) {
            return DefaultPermissionOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取默认权限" },
            )
        }
        val data = response.obj() ?: return DefaultPermissionOutcome(true, DefaultMediaPermission())
        val permission = DefaultMediaPermission(
            mediaPermission = data.int("media_permission"),
            mediaDbGuids = parseGuidList(data.arr("mediadb_list")),
        )
        return DefaultPermissionOutcome(true, permission)
    }

    suspend fun updateDefaultUserPermission(
        mediaPermission: Int,
        mediaDbGuids: List<String>,
    ): ApiActionResult {
        val body = JSONObject().put("media_permission", mediaPermission)
        if (mediaPermission == MediaUserInfo.PERMISSION_PART) {
            body.put("mediadb_list", JSONArray(mediaDbGuids))
        }
        val response = call("/v/api/v1/manager/template/permission", "POST", body = body)
        return response.toActionResult("更新默认权限失败")
    }

    suspend fun getAdminMediaLibrariesOutcome(): AdminLibrariesOutcome {
        val response = call("/v/api/v1/mdb/list", "GET")
        if (!response.success) {
            return AdminLibrariesOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取媒体库列表" },
            )
        }
        val array = response.array()
            ?: response.obj()?.arr("list")
            ?: response.obj()?.arr("mdbs")
            ?: JSONArray()
        val libraries = buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(parseAdminMediaLibrary(json))
            }
        }
        return AdminLibrariesOutcome(true, libraries)
    }

    suspend fun getAdminMediaLibraryOutcome(guid: String): AdminLibraryOutcome {
        val response = call("/v/api/v1/mdb/$guid", "GET")
        if (!response.success) {
            return AdminLibraryOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取媒体库详情" },
            )
        }
        val data = response.obj()?.obj("mdb") ?: response.obj()
            ?: return AdminLibraryOutcome(false, message = "媒体库不存在")
        return AdminLibraryOutcome(true, parseAdminMediaLibrary(data))
    }

    suspend fun createMediaLibrary(library: AdminMediaLibrary): ApiActionResult {
        val response = call(
            "/v/api/v1/mdb/create",
            "PUT",
            body = buildAdminLibraryBody(library, includeGuid = false),
        )
        return response.toActionResult("创建媒体库失败")
    }

    suspend fun updateMediaLibrary(library: AdminMediaLibrary): ApiActionResult {
        if (library.guid.isBlank()) return ApiActionResult(false, "媒体库标识为空")
        val response = call(
            "/v/api/v1/mdb/${library.guid}",
            "POST",
            body = buildAdminLibraryBody(library, includeGuid = true),
        )
        return response.toActionResult("更新媒体库失败")
    }

    suspend fun deleteMediaLibrary(guid: String): ApiActionResult {
        val response = call(
            "/v/api/v1/mdb/$guid",
            "DELETE",
            body = JSONObject().put("guid", guid),
        )
        return response.toActionResult("删除媒体库失败")
    }

    suspend fun scanMediaLibrary(guid: String, dirList: List<String> = emptyList()): ApiActionResult {
        val body = JSONObject().put("guid", guid)
        if (dirList.isNotEmpty()) body.put("dir_list", JSONArray(dirList))
        val response = call("/v/api/v1/mdb/scan/$guid", "POST", body = body)
        return response.toActionResult("扫描媒体库失败")
    }

    suspend fun scanAllMediaLibraries(): ApiActionResult {
        val response = call("/v/api/v1/mdb/scanall", "POST", body = JSONObject())
        return response.toActionResult("扫描全部媒体库失败")
    }

    suspend fun refreshMediaLibrary(guid: String): ApiActionResult {
        val response = call(
            "/v/api/v1/mdb/refresh",
            "POST",
            body = JSONObject().put("mdb_guid", guid),
        )
        return response.toActionResult("刷新元数据失败")
    }

    suspend fun getAuthorizedDirsOutcome(): AuthorizedDirsOutcome {
        val response = call("/v/api/v1/server/getAppAuthorizedDir", "GET")
        if (!response.success) {
            return AuthorizedDirsOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取可访问目录" },
            )
        }
        val data = response.obj()
        val array = data?.arr("authDirList") ?: response.array()
        val dirs = buildList {
            if (array != null) {
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    val path = json.str("path")
                    if (path.isBlank()) continue
                    add(
                        AuthorizedDir(
                            path = path,
                            storageType = json.int("storageType"),
                            type = json.int("type"),
                            comment = json.str("comment"),
                        ),
                    )
                }
            }
        }
        return AuthorizedDirsOutcome(
            success = true,
            isFnOS = data?.bool("isFnOS") != false,
            dirs = dirs,
        )
    }

    suspend fun getServerInfoOutcome(): ServerInfoOutcome {
        val response = call("/v/api/v1/server/info", "GET")
        if (!response.success) {
            return ServerInfoOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取服务器设置" },
            )
        }
        val data = response.obj()
            ?: return ServerInfoOutcome(false, message = "服务器未返回设置数据")
        val gpusResponse = call("/v/api/v1/server/gpu/list", "GET")
        val gpusArray = gpusResponse.array()
            ?: gpusResponse.obj()?.arr("list")
        val gpus = buildList {
            if (gpusArray != null) {
                for (index in 0 until gpusArray.length()) {
                    val json = gpusArray.optJSONObject(index) ?: continue
                    add(
                        GpuInfo(
                            sequence = json.int("sequence").takeIf { it > 0 } ?: (index + 1),
                            model = json.str("model"),
                        ),
                    )
                }
            }
        }
        return ServerInfoOutcome(true, parseMediaServerInfo(data), gpus)
    }

    suspend fun updateServerInfo(info: MediaServerInfo): ApiActionResult {
        val data = runCatching { JSONObject(info.rawJson) }.getOrElse { JSONObject() }
        data.put("name", info.name.trim())
        data.put("lan", info.language)
        data.put("gpu_acc", if (info.gpuAcc) 1 else 0)
        data.put("gpu_prefer", info.gpuPrefer)
        data.put("cpu_allow_decoding", if (info.cpuAllowDecoding) 1 else 0)
        data.put("file_monitor", if (info.fileMonitor) 1 else 0)
        data.put("direct_link_enable", if (info.directLinkEnable) 1 else 0)
        data.put("direct_link_allowed_level", info.directLinkAllowedLevel)
        data.put("meta_dir_vol_index", info.metaDirVolIndex)
        data.put("mediasrv_cache_vol_index", info.cacheVolIndex)
        val response = call("/v/api/v1/server/info", "POST", body = data)
        return response.toActionResult("保存服务器设置失败")
    }

    suspend fun getTaskSchedules(): TaskScheduleOutcome {
        val response = call("/v/api/v1/task/schedule/list", "GET")
        if (!response.success) {
            return TaskScheduleOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取任务计划" },
            )
        }
        val array = response.array()
            ?: response.obj()?.arr("list")
            ?: response.obj()?.arr("plans")
            ?: response.obj()?.arr("schedules")
            ?: response.obj()?.arr("items")
        val items = buildList {
            if (array != null) {
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    val name = json.str("name")
                    val type = json.str("type")
                    val fallbackTitle = json.str("title")
                        .ifBlank { json.str("plan_name") }
                        .ifBlank { json.str("task_name") }
                        .ifBlank { json.str("label") }
                    val title = (taskTitle(name, type).ifBlank { fallbackTitle })
                        .ifBlank { "计划任务 ${index + 1}" }
                    val detail = json.str("description")
                        .ifBlank { json.str("desc") }
                        .ifBlank { json.str("remark") }
                        .ifBlank { taskDescription(name, type) }
                    val schedule = json.str("schedule")
                        .ifBlank { json.str("cron") }
                        .ifBlank { json.str("time") }
                        .ifBlank { json.optJSONObject("schedule")?.toString().orEmpty() }
                        .ifBlank { json.str("plan") }
                    val enabled = when {
                        json.has("enabled") -> json.bool("enabled")
                        json.has("is_enabled") -> json.bool("is_enabled")
                        json.has("status") -> json.int("status") != 0
                        else -> null
                    }
                    add(
                        TaskScheduleItem(
                            title = title,
                            description = detail,
                            schedule = schedule,
                            enabled = enabled,
                            name = name,
                            type = type,
                            status = json.int("status"),
                            interval = json.int("interval"),
                            totalCount = json.int("total_count"),
                            finishedCount = json.int("finished_count"),
                            lastRunStartTimeMs = json.long("last_run_start_time"),
                            lastRunEndTimeMs = json.long("last_run_end_time"),
                        ),
                    )
                }
            }
        }
        return TaskScheduleOutcome(success = true, items = items)
    }

    suspend fun getTaskScheduleSettingOutcome(): TaskScheduleSettingOutcome {
        val response = call(
            "/v/api/v1/task/schedule/getSetting",
            "POST",
            body = JSONObject(),
        )
        if (!response.success) {
            return TaskScheduleSettingOutcome(
                success = false,
                message = response.message.ifBlank { "无法读取任务计划开关" },
            )
        }
        val raw = response.obj()?.opt("task_switch")
        val enabled = when (raw) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw == "1" || raw.equals("true", ignoreCase = true)
            else -> false
        }
        return TaskScheduleSettingOutcome(success = true, enabled = enabled)
    }

    suspend fun setTaskScheduleSetting(enabled: Boolean): ApiActionResult {
        val response = call(
            "/v/api/v1/task/schedule/set",
            "POST",
            body = JSONObject().put("task_switch", if (enabled) "1" else "0"),
        )
        return response.toActionResult(if (enabled) "开启任务计划失败" else "关闭任务计划失败")
    }

    /** Available transcode download quality tiers for an item, e.g. 1080p / 720p / 480p. */
    suspend fun getDownloadResolutions(itemGuid: String): List<String> {
        if (itemGuid.isBlank()) return emptyList()
        val response = call("/v/api/v1/download/resolution/$itemGuid", "GET")
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotBlank() && value !in this) add(value)
            }
        }
    }

    suspend fun logout(): ApiEnvelope = call("/v/api/v1/user/logout", "POST", body = JSONObject())

    suspend fun getMediaDbList(): List<MediaLibrary> {
        val response = call("/v/api/v1/mediadb/list", "GET")
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(
                    MediaLibrary(
                        guid = json.str("guid"),
                        title = json.str("title").ifBlank { json.str("name") },
                        category = json.str("category"),
                        poster = json.str("poster"),
                        count = json.int("count").takeIf { it > 0 }
                            ?: json.int("total").takeIf { it > 0 }
                            ?: 0,
                    ),
                )
            }
        }
    }

    suspend fun getMediaSum(): Map<String, Int> {
        val response = call("/v/api/v1/mediadb/sum", "GET")
        val obj = response.obj() ?: return emptyMap()
        return buildMap {
            obj.keys().forEach { key ->
                val value = obj.opt(key)
                if (value is Number) put(key, value.toInt())
            }
        }
    }

    suspend fun getPlayList(): List<PlayListItem> {
        val response = call("/v/api/v1/play/list", "GET")
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(parsePlayListItem(json))
            }
        }
    }

    suspend fun getItemList(
        ancestorGuid: String,
        page: Int = 1,
        pageSize: Int = 60,
        sortColumn: String = "create_time",
        sortType: String = "DESC",
        tags: JSONObject? = null,
        includeFolders: Boolean = true,
        excludeGroupedVideo: Boolean = true,
        parentGuid: String = "",
    ): ItemListPage {
        val body = JSONObject()
            .put("ancestor_guid", ancestorGuid)
            .put(
                "tags",
                tags ?: JSONObject().put(
                    "type",
                    JSONArray().apply {
                        put("Movie")
                        put("TV")
                        put("Directory")
                        put("Video")
                    },
                ),
            )
            .put("exclude_grouped_video", if (excludeGroupedVideo) 1 else 0)
            .put("sort_type", sortType)
            .put("sort_column", sortColumn)
            .put("page", page)
            .put("page_size", pageSize)
        if (parentGuid.isNotBlank()) {
            body.put("parent_guid", parentGuid)
        }
        if (!includeFolders) {
            body.optJSONObject("tags")?.put("type", JSONArray().apply { put("Movie"); put("TV"); put("Video") })
        }
        val response = call("/v/api/v1/item/list", "POST", body = body)
        val data = response.obj() ?: return ItemListPage()
        val list = data.arr("list")
        val items = buildList {
            if (list != null) {
                for (index in 0 until list.length()) {
                    val json = list.optJSONObject(index) ?: continue
                    add(parseMediaItem(json))
                }
            }
        }
        return ItemListPage(
            total = data.int("total"),
            list = items,
            mdbName = data.str("mdb_name"),
            dir = data.str("dir"),
        )
    }

    suspend fun search(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        val response = call("/v/api/v1/search/list", "GET", query = mapOf("q" to query))
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(parseMediaItem(json))
            }
        }
    }

    suspend fun getItemDetail(guid: String): MediaItem? {
        val response = call("/v/api/v1/item/$guid", "GET")
        val data = response.obj() ?: return null
        return parseMediaItem(data)
    }

    suspend fun getSeasonList(tvGuid: String): List<Season> {
        val response = call("/v/api/v1/season/list/$tvGuid", "GET")
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(
                    Season(
                        guid = json.str("guid"),
                        title = json.str("title"),
                        parentGuid = json.str("parent_guid"),
                        seasonNumber = json.int("season_number"),
                        episodeNumber = json.int("episode_number"),
                        localNumberOfEpisodes = json.int("local_number_of_episodes"),
                        poster = json.str("poster"),
                    ),
                )
            }
        }
    }

    suspend fun getEpisodeList(seasonGuid: String): List<Episode> {
        val response = call("/v/api/v1/episode/list/$seasonGuid", "GET")
        if (!response.success) return emptyList()
        val array = response.array() ?: response.obj()?.arr("list") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                add(
                    Episode(
                        guid = json.str("guid"),
                        title = json.str("title"),
                        tvTitle = json.str("tv_title"),
                        parentGuid = json.str("parent_guid"),
                        parentTitle = json.str("parent_title"),
                        seasonNumber = json.int("season_number"),
                        episodeNumber = json.int("episode_number"),
                        poster = json.str("poster").ifBlank { json.str("still_path") },
                        durationSec = json.int("duration"),
                        watchedTs = json.int("watched_ts").takeIf { it > 0 } ?: json.int("ts"),
                        watched = json.int("watched") == 1,
                        overview = json.str("overview"),
                    ),
                )
            }
        }
    }

    suspend fun getPlayInfo(itemGuid: String, mediaGuid: String = ""): PlayInfo? {
        val body = JSONObject().put("item_guid", itemGuid)
        if (mediaGuid.isNotBlank()) body.put("media_guid", mediaGuid)
        val response = call("/v/api/v1/play/info", "POST", body = body)
        val data = response.obj() ?: return null
        val item = data.obj("item")?.let { parseMediaItem(it) }
        val playConfig = data.obj("play_config")
        return PlayInfo(
            guid = data.str("guid"),
            parentGuid = data.str("parent_guid"),
            grandGuid = data.str("grand_guid"),
            mediaGuid = data.str("media_guid"),
            videoGuid = data.str("video_guid"),
            audioGuid = data.str("audio_guid"),
            subtitleGuid = data.str("subtitle_guid"),
            tsSec = data.int("ts"),
            durationSec = item?.durationSec ?: data.int("duration"),
            type = mediaType(data.str("type")),
            item = item,
            skipOpening = playConfig?.nullableInt("skip_opening"),
            skipEnding = playConfig?.nullableInt("skip_ending"),
        )
    }

    data class StreamList(
        val videoStreams: List<VideoTrack> = emptyList(),
        val audioStreams: List<AudioTrack> = emptyList(),
        val subtitleStreams: List<SubtitleTrack> = emptyList(),
        val files: List<StreamFileInfo> = emptyList(),
    )

    suspend fun getStreamList(itemGuid: String): StreamList {
        val response = call("/v/api/v1/stream/list/$itemGuid", "GET")
        val data = response.obj() ?: return StreamList()
        return StreamList(
            videoStreams = parseVideoStreams(data.arr("video_streams")),
            audioStreams = parseAudioStreams(data.arr("audio_streams")),
            subtitleStreams = parseSubtitleStreams(data.arr("subtitle_streams")),
            files = parseFiles(data.arr("files")),
        )
    }

    suspend fun getStream(mediaGuid: String, account: String): StreamInfo? {
        val body = JSONObject()
            .put("media_guid", mediaGuid)
            .put("ip", accountToUuid(account))
            .put("level", 1)
            .put(
                "header",
                // Match official trim_player UA so fnOS signs 115 / cloud / STRM direct
                // links consistently and returns the matching downstream headers.
                JSONObject().put("User-Agent", JSONArray().put(STREAM_USER_AGENT)),
            )
        val response = call("/v/api/v1/stream", "POST", body = body)
        val data = response.obj() ?: return null
        return parseStreamResponse(data)
    }

    /**
     * Asks the media server for a play link. For HDR / 10-bit / 8K sources this
     * starts a server-side transcode (H.264 + SDR) that the SDK player can
     * decode reliably; the plain range URL is used as a fallback.
     */
    suspend fun requestPlayLink(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        videoEncoder: String,
        resolution: String,
        bitrate: Long,
        startTimestamp: Int,
        audioEncoder: String,
        audioGuid: String,
        subtitleGuid: String,
        channels: Int,
        forcedSdr: Boolean,
    ): String? = requestPlayLinkOutcome(
        itemGuid = itemGuid,
        mediaGuid = mediaGuid,
        videoGuid = videoGuid,
        videoEncoder = videoEncoder,
        resolution = resolution,
        bitrate = bitrate,
        startTimestamp = startTimestamp,
        audioEncoder = audioEncoder,
        audioGuid = audioGuid,
        subtitleGuid = subtitleGuid,
        channels = channels,
        forcedSdr = forcedSdr,
    ).playLink

    suspend fun requestPlayLinkOutcome(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        videoEncoder: String,
        resolution: String,
        bitrate: Long,
        startTimestamp: Int,
        audioEncoder: String,
        audioGuid: String,
        subtitleGuid: String,
        channels: Int,
        forcedSdr: Boolean,
    ): PlayLinkOutcome {
        val body = JSONObject()
            .put("item_guid", itemGuid)
            .put("media_guid", mediaGuid)
            .put("video_guid", videoGuid)
            .put("video_encoder", videoEncoder)
            .put("resolution", resolution)
            .put("bitrate", bitrate)
            .put("startTimestamp", startTimestamp)
            .put("audio_encoder", audioEncoder)
            .put("audio_guid", audioGuid)
            .put("subtitle_guid", subtitleGuid)
            .put("channels", channels)
            .put("forced_sdr", if (forcedSdr) 1 else 0)
        val response = call("/v/api/v1/play/play", "POST", body = body)
        val data = response.obj()
        val link = data?.str("play_link").orEmpty().takeIf { it.isNotBlank() }
        Log.i("FntvPlayer", "play/play code=${response.code} msg=${response.message} hasLink=${link != null}")
        return PlayLinkOutcome(
            playLink = link,
            code = response.code,
            message = response.message,
        )
    }

    fun absoluteUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = normalizedBaseUrl
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    /**
     * Picks the stream that will actually be played and returns the target
     * (possibly a cloud direct URL) plus the headers needed by the local
     * proxy. The SDK player only accepts a URL, so auth headers are added
     * by [com.qiaokes.fntv.spatial.data.remote.LocalPlaybackProxy].
     */
    suspend fun resolveStreamTarget(
        itemGuid: String,
        sourceIndex: Int,
        useNasLocal: Boolean,
        account: String,
    ): Pair<StreamTarget, StreamInfo>? {
        val list = getStreamList(itemGuid)
        if (list.videoStreams.isEmpty()) return null
        val selected = list.videoStreams.getOrNull(sourceIndex) ?: list.videoStreams.first()
        val stream = getStream(selected.mediaGuid, account) ?: return null
        return makeStreamTarget(selected.mediaGuid, stream, list.files, useNasLocal) to stream
    }

    fun makeStreamTarget(
        mediaGuid: String,
        stream: StreamInfo,
        files: List<StreamFileInfo>,
        useNasLocal: Boolean,
    ): StreamTarget {
        return makeStreamTargets(mediaGuid, stream, files, useNasLocal).first
    }

    fun makeStreamTargets(
        mediaGuid: String,
        stream: StreamInfo,
        files: List<StreamFileInfo>,
        useNasLocal: Boolean,
    ): Pair<StreamTarget, StreamTarget?> {
        val fileName = stream.fileStream?.fileName?.takeIf { it.isNotBlank() }
            ?: files.firstOrNull { it.fileName.isNotBlank() }?.fileName
            ?: stream.fileStream?.path?.takeIf { it.isNotBlank() }
            ?: ""
        val nasHeaders = linkedMapOf<String, String>()
        nasHeaders["User-Agent"] = FntvHttp.USER_AGENT
        if (token.isNotBlank()) nasHeaders["Authorization"] = token
        val cookie = buildCookieHeader()
        if (cookie.isNotBlank()) nasHeaders["Cookie"] = cookie
        val cloudType = stream.cloudStorageInfo?.type ?: 0
        val nasTarget = StreamTarget(
            url = "$normalizedBaseUrl/v/api/v1/media/range/$mediaGuid",
            headers = nasHeaders,
            isCloudDirect = false,
            cloudType = cloudType,
            fileName = fileName,
            isHls = false,
        )
        if (useNasLocal) return nasTarget to null

        val reachableLinks = stream.directLinks.filter { link ->
            link.url.isNotBlank() && !isDeviceUnreachableLoopback(absoluteUrl(link.url.trim()))
        }
        val direct = selectBestDirectLink(reachableLinks)
        if (direct != null) {
            val resolvedUrl = absoluteUrl(direct.url.trim())
            val headers = linkedMapOf<String, String>()
            stream.responseHeaders.forEach { (key, value) ->
                if (value.isNotBlank() && !isHopByHopOrControlledHeader(key)) {
                    headers[key] = value
                }
            }
            val defaultDirectUa = if (cloudType == CloudStorageInfo.TYPE_BAIDU) {
                BAIDU_USER_AGENT
            } else {
                STREAM_USER_AGENT
            }
            headers["User-Agent"] = stream.userAgent.ifBlank { defaultDirectUa }
            if (stream.cloudCookie.isNotBlank()) {
                headers["Cookie"] = stream.cloudCookie
            } else {
                headers.keys.removeAll { it.equals("Cookie", ignoreCase = true) }
            }
            val isHlsLink = direct.isM3u8 || resolvedUrl.contains(".m3u8", ignoreCase = true)
            return StreamTarget(
                url = resolvedUrl,
                headers = headers,
                isCloudDirect = true,
                cloudType = cloudType,
                fileName = fileName,
                isHls = isHlsLink,
            ) to nasTarget
        }
        return nasTarget to null
    }

    suspend fun quitPlayLink(playLink: String) {
        if (playLink.isBlank()) return
        val body = JSONObject()
            .put("req", "media.quit")
            .put("reqid", "1234567890ABCDEF")
            .put("playLink", playLink)
        runCatching { call("/v/api/v1/media/p", "POST", body = body) }
    }

    suspend fun recordPlayStatus(
        itemGuid: String,
        mediaGuid: String,
        videoGuid: String,
        audioGuid: String,
        subtitleGuid: String,
        tsSec: Int,
        durationSec: Int,
        playbackSpeed: Float = 1f,
        playLink: String? = null,
        resolution: String = "",
        bitrate: Long = 0L,
    ): Boolean {
        val body = JSONObject(
            buildRecordPlayStatusFields(
                itemGuid = itemGuid,
                mediaGuid = mediaGuid,
                videoGuid = videoGuid,
                audioGuid = audioGuid,
                subtitleGuid = subtitleGuid,
                tsSec = tsSec,
                durationSec = durationSec,
                playbackSpeed = playbackSpeed,
                playLink = playLink,
                resolution = resolution,
                bitrate = bitrate,
            ),
        )
        val extraHeaders = if (itemGuid.isNotBlank() && mediaGuid.isNotBlank()) {
            mapOf("Referer" to "$normalizedBaseUrl/v/video/$itemGuid?media_guid=$mediaGuid")
        } else {
            emptyMap()
        }
        val response = call("/v/api/v1/play/record", "POST", body = body, extraHeaders = extraHeaders)
        if (!playLink.isNullOrBlank()) {
            Log.i(
                "FntvPlayer",
                "transcode heartbeat ok=${response.success} code=${response.code} ts=$tsSec res=$resolution bps=$bitrate",
            )
        }
        return response.success
    }

    suspend fun setSkipConfig(parentGuid: String, skipStart: Int, skipEnd: Int): Boolean {
        val body = JSONObject()
            .put("parent_guid", parentGuid)
            .put("skip_start", skipStart)
            .put("skip_end", skipEnd)
        return call("/v/api/v1/play/setConfigByItem", "POST", body = body).success
    }

    suspend fun setFavorite(guid: String, favorite: Boolean): Boolean {
        val method = if (favorite) "PUT" else "DELETE"
        return call("/v/api/v1/item/favorite", method, body = JSONObject().put("item_guid", guid)).success
    }

    suspend fun setWatched(guid: String, watched: Boolean): Boolean {
        val method = if (watched) "POST" else "DELETE"
        return call("/v/api/v1/item/watched", method, body = JSONObject().put("item_guid", guid)).success
    }

    suspend fun downloadSubtitle(guid: String): String? {
        // Subtitle endpoints return raw SRT/ASS/WebVTT bytes (often UTF-16LE, GB18030,
        // or Big5 without an HTTP charset header). Capture raw bytes directly so
        // OkHttp's default UTF-8 decoding never corrupts non-UTF-8 characters into U+FFFD.
        val outcome = http.call(
            baseUrl = normalizedBaseUrl,
            path = "/v/api/v1/subtitle/dl/$guid",
            method = "GET",
            token = token,
            accessCookie = accessCookie,
            trustAll = trustAll,
            isFnConnect = isFnConnect,
            timeoutSeconds = 60,
            captureRawBytes = true,
        )
        if (!outcome.isSuccessful) return null
        val raw = outcome.rawBody
        val decoded = if (raw != null) {
            decodeSubtitleBytes(raw, outcome.charset)
        } else {
            decodeSubtitleBody(outcome.body)
        }
        return decoded.takeIf { it.isNotBlank() }
    }

    /**
     * fnOS normally returns raw SRT/ASS/WebVTT bytes. Some builds wrap the payload in
     * the usual `{code,data}` envelope, and occasionally base64-encode it. Decode the
     * underlying raw bytes with [SubtitleTextDecoder] so GB18030/Big5/UTF-16/Shift-JIS
     * sidecars never turn into mojibake.
     */
    internal fun decodeSubtitleBytes(raw: ByteArray, headerCharset: Charset? = null): String {
        if (raw.isEmpty()) return ""
        val decoded = SubtitleTextDecoder.decode(raw, headerCharset)
        return decodeSubtitleBody(decoded)
    }

    private fun decodeSubtitleBody(body: String): String {
        val trimmed = body.trimStart('\uFEFF', ' ', '\n', '\r')
        if (!trimmed.startsWith("{")) return body
        return runCatching {
            val json = JSONObject(trimmed)
            val data = json.opt("data")
            if (data is String && data.isNotBlank()) {
                val decoded = runCatching {
                    val decodedBytes = Base64.decode(data, Base64.DEFAULT)
                    SubtitleTextDecoder.decode(decodedBytes)
                }.getOrNull()
                if (decoded != null &&
                    (decoded.contains("-->") ||
                        decoded.contains("[Events]", ignoreCase = true) ||
                        decoded.contains("Dialogue:", ignoreCase = true) ||
                        decoded.trimStart('\uFEFF').startsWith("WEBVTT"))
                ) {
                    decoded
                } else {
                    data
                }
            } else {
                body
            }
        }.getOrDefault(body)
    }

    /** Fetch an HLS playlist / segment with the same media auth headers. */
    suspend fun fetchText(url: String, headers: Map<String, String>, readTimeoutSeconds: Long = 12L): String? {
        val bytes = http.fetchBytesCancellable(
            url = url,
            headers = headers,
            trustAll = trustAll,
            readTimeoutSeconds = readTimeoutSeconds,
        ) ?: return null
        return SubtitleTextDecoder.decode(bytes)
    }

    internal fun fetchPoster(path: String): ByteArray? =
        http.fetchBytes(imageUrl(path), imageHeaders(path), trustAll)

    fun imageUrl(path: String): String {
        if (path.isBlank()) return ""
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val normalized = if (path.startsWith("/")) path else "/$path"
        return if (normalized.startsWith("/v/api/")) {
            "$normalizedBaseUrl$normalized"
        } else {
            "$normalizedBaseUrl/v/api/v1/sys/img$normalized"
        }
    }

    fun imageHeaders(path: String): Map<String, String> {
        val imageUrl = imageUrl(path)
        val urlPath = runCatching {
            val rawPath = imageUrl.toHttpUrlOrNull()?.encodedPath ?: "/v/api/v1/sys/img$path"
            // For FN Connect (https://5ddd.com/<fnId>/v/api/...), Authx signs `/v/...` without `/<fnId>`.
            val apiIdx = rawPath.indexOf("/v/")
            if (apiIdx > 0) rawPath.substring(apiIdx) else rawPath
        }.getOrElse { "/v/api/v1/sys/img$path" }
        val query = runCatching {
            imageUrl.toHttpUrlOrNull()?.let { url ->
                buildMap {
                    url.queryParameterNames.forEach { name ->
                        url.queryParameterValues(name).firstOrNull()?.let { put(name, it) }
                    }
                }
            } ?: emptyMap()
        }.getOrElse { emptyMap() }
        val headers = linkedMapOf<String, String>()
        headers["User-Agent"] = FntvHttp.USER_AGENT
        headers["Accept"] = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        if (token.isNotBlank()) headers["Authorization"] = token
        headers["Authx"] = run {
            // Authx for image requests uses the same path/query signature.
            val nonce = FntvHttp.randomNonce()
            val timestamp = System.currentTimeMillis()
            val dataMd5 = if (query.isEmpty()) FntvHttp.md5("") else FntvHttp.md5(
                query.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" },
            )
            val sign = FntvHttp.md5(
                listOf(
                    "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh",
                    urlPath,
                    nonce,
                    timestamp.toString(),
                    dataMd5,
                    "16CCEB3D-AB42-077D-36A1-F355324E4237",
                ).joinToString("_"),
            )
            "nonce=$nonce&timestamp=$timestamp&sign=$sign"
        }
        val cookie = buildCookieHeader()
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        return headers
    }

    fun buildCookieHeader(): String {
        val parts = mutableListOf<String>()
        if (token.isNotBlank()) {
            parts += "Trim-MC-token=$token"
            parts += "authorization=$token"
        }
        if (accessCookie.isNotBlank()) parts += accessCookie
        val merged = parts.joinToString("; ")
        if ((isFnConnect || normalizedBaseUrl.contains("5ddd.com")) && !merged.lowercase().contains("mode=relay")) {
            return if (merged.isBlank()) "mode=relay" else "$merged; mode=relay"
        }
        return merged
    }

    private suspend fun call(
        path: String,
        method: String,
        body: JSONObject? = null,
        query: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
        allowApiRedirect: Boolean = true,
        timeoutSeconds: Long = 30,
    ): ApiEnvelope {
        val outcome = http.call(
            baseUrl = normalizedBaseUrl,
            path = path,
            method = method,
            token = token,
            accessCookie = accessCookie,
            body = body,
            query = query,
            extraHeaders = extraHeaders,
            trustAll = trustAll,
            isFnConnect = isFnConnect,
            allowApiRedirect = allowApiRedirect,
            timeoutSeconds = timeoutSeconds,
        )
        return ApiEnvelope.from(outcome)
    }

    companion object {
        private const val TAG = "FntvApi"
        const val STREAM_USER_AGENT = "trim_player"
        const val BAIDU_USER_AGENT = "pan.baidu.com"

        internal fun parseStreamResponse(data: JSONObject): StreamInfo {
            val header = data.obj("header")
            val responseHeaders = linkedMapOf<String, String>()
            var cookieText = ""
            var userAgent = ""
            if (header != null) {
                val keys = header.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val values = extractHeaderValues(header.opt(key))
                    if (values.isEmpty()) continue
                    when {
                        key.equals("Cookie", ignoreCase = true) -> {
                            cookieText = values.joinToString("; ")
                            responseHeaders["Cookie"] = cookieText
                        }
                        key.equals("User-Agent", ignoreCase = true) -> {
                            userAgent = values.first()
                            responseHeaders["User-Agent"] = userAgent
                        }
                        else -> {
                            responseHeaders[key] = values.first()
                        }
                    }
                }
            }
            val cloud = data.obj("cloud_storage_info")?.let {
                CloudStorageInfo(
                    type = it.int("cloud_storage_type"),
                    nickname = it.str("cloud_nick_name"),
                    valid = it.bool("valid"),
                    disabled = it.bool("disabled"),
                    isVip = it.bool("is_vip"),
                )
            }
            val direct = buildList {
                data.arr("direct_link_qualities")?.let { array ->
                    for (index in 0 until array.length()) {
                        val json = array.optJSONObject(index) ?: continue
                        add(
                            DirectLink(
                                url = json.str("url"),
                                resolution = json.str("resolution"),
                                bitrate = json.long("bitrate"),
                                isM3u8 = json.bool("is_m3u8"),
                                expiredAt = json.long("expired_at"),
                            ),
                        )
                    }
                }
            }
            return StreamInfo(
                videoStream = data.obj("video_stream")?.let { parseVideoTrack(it) },
                audioStreams = parseAudioStreams(data.arr("audio_streams")),
                subtitleStreams = parseSubtitleStreams(data.arr("subtitle_streams")),
                fileStream = data.obj("file_stream")?.let { parseFile(it) },
                cloudStorageInfo = cloud,
                cloudCookie = cookieText,
                userAgent = userAgent,
                responseHeaders = responseHeaders,
                directLinks = direct,
                qualities = parseQualities(data.arr("qualities")),
            )
        }

        private fun extractHeaderValues(raw: Any?): List<String> = when (raw) {
            is JSONArray -> buildList {
                for (index in 0 until raw.length()) {
                    val value = raw.optString(index).trim()
                    if (value.isNotBlank() && value != "null") add(value)
                }
            }
            is String -> raw.trim().takeIf { it.isNotBlank() && it != "null" }?.let(::listOf).orEmpty()
            else -> emptyList()
        }

        /**
         * Selects the best freshly returned direct link from `/v/api/v1/stream`.
         * Never compares `expired_at` against the headset's local wall clock:
         * device clocks can be skewed relative to NAS/cloud servers (or `expired_at`
         * may be a relative TTL), which would falsely discard valid fresh links.
         * Truly expired links fail over automatically via HTTP 403/410 fallback.
         */
        internal fun selectBestDirectLink(directLinks: List<DirectLink>): DirectLink? {
            val valid = directLinks.filter { it.url.isNotBlank() }
            if (valid.isEmpty()) return null
            // Prefer progressive direct links (instant keyframe seek + lossless codecs),
            // but accept HLS (.m3u8) direct links when that is the only available STRM source.
            return valid.firstOrNull { !it.isM3u8 && !it.url.contains(".m3u8", ignoreCase = true) }
                ?: valid.first()
        }

        /**
         * STRM files hosted on the NAS often point to `127.0.0.1` or `localhost`
         * (e.g., Alist/OpenList/CloudDrive2 running alongside fnOS). On the headset
         * loopback refers to the headset itself, so skip direct play and use NAS proxy.
         */
        internal fun isDeviceUnreachableLoopback(url: String): Boolean {
            val host = url.toHttpUrlOrNull()?.host?.lowercase()?.trim('[', ']') ?: return false
            return host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host == "0.0.0.0" ||
                host.startsWith("127.")
        }

        internal fun redactUrlForLog(url: String): String {
            val parsed = url.toHttpUrlOrNull() ?: return url.substringBefore('?').take(64)
            val portPart = if ((parsed.scheme == "http" && parsed.port == 80) ||
                (parsed.scheme == "https" && parsed.port == 443)
            ) "" else ":${parsed.port}"
            val lastSeg = parsed.pathSegments.lastOrNull().orEmpty().take(32)
            return "${parsed.scheme}://${parsed.host}$portPart/.../$lastSeg"
        }

        private fun isHopByHopOrControlledHeader(name: String): Boolean =
            name.equals("Host", ignoreCase = true) ||
                name.equals("Content-Length", ignoreCase = true) ||
                name.equals("Range", ignoreCase = true) ||
                name.equals("If-Range", ignoreCase = true) ||
                name.equals("Connection", ignoreCase = true) ||
                name.equals("Accept-Encoding", ignoreCase = true) ||
                name.equals("User-Agent", ignoreCase = true) ||
                name.equals("Cookie", ignoreCase = true)

        internal fun buildRecordPlayStatusFields(
            itemGuid: String,
            mediaGuid: String,
            videoGuid: String,
            audioGuid: String,
            subtitleGuid: String,
            tsSec: Int,
            durationSec: Int,
            playbackSpeed: Float = 1f,
            playLink: String? = null,
            resolution: String = "",
            bitrate: Long = 0L,
        ): Map<String, Any> = linkedMapOf<String, Any>(
            "item_guid" to itemGuid,
            "media_guid" to mediaGuid,
            "video_guid" to videoGuid,
            "audio_guid" to audioGuid,
            "subtitle_guid" to subtitleGuid,
            "ts" to tsSec,
            "duration" to durationSec,
            "playback_speed" to playbackSpeed,
        ).apply {
            if (resolution.isNotBlank()) put("resolution", resolution)
            if (bitrate > 0L) put("bitrate", bitrate)
            if (!playLink.isNullOrBlank()) put("play_link", playLink)
        }

        fun accountToUuid(account: String): String {
            if (account.isBlank()) return "00000000-0000-0000-0000-000000000000"
            val digest = MessageDigest.getInstance("SHA-1").digest(account.toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }.substring(0, 32)
            return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
        }

        fun mediaType(value: String): MediaType = when (value.lowercase()) {
            "movie" -> MediaType.MOVIE
            "tv" -> MediaType.TV
            "season" -> MediaType.SEASON
            "episode" -> MediaType.EPISODE
            "video" -> MediaType.VIDEO
            "directory", "folder" -> MediaType.DIRECTORY
            "mediadb" -> MediaType.MEDIA_DB
            else -> MediaType.UNKNOWN
        }
    }
}

// ---- JSON helpers -------------------------------------------------------

private fun JSONObject.str(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val value = opt(key)
    return when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> ""
    }.let { if (it == "null") "" else it }
}

private fun JSONObject.int(key: String): Int {
    if (!has(key) || isNull(key)) return 0
    return when (val value = opt(key)) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: 0
        else -> 0
    }
}

private fun JSONObject.nullableInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }
}

private fun JSONObject.long(key: String): Long {
    if (!has(key) || isNull(key)) return 0L
    return when (val value = opt(key)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        else -> 0L
    }
}

private fun JSONObject.bool(key: String): Boolean {
    if (!has(key) || isNull(key)) return false
    return when (val value = opt(key)) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.equals("true", true) || value == "1"
        else -> false
    }
}

private fun JSONObject.obj(key: String): JSONObject? =
    if (!has(key) || isNull(key)) null else optJSONObject(key)

private fun JSONObject.arr(key: String): JSONArray? =
    if (!has(key) || isNull(key)) null else optJSONArray(key)

// ---- Model parsers ------------------------------------------------------

private fun parseMediaItem(json: JSONObject): MediaItem {
    val mediaStream = json.obj("media_stream")
    val resolutions = buildList {
        mediaStream?.arr("resolutions")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index).takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
    }
    val audioTypes = buildList {
        mediaStream?.arr("audio_type")?.let { array ->
            for (index in 0 until array.length()) {
                array.optString(index).takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
    }
    return MediaItem(
        guid = json.str("guid").ifBlank { json.str("item_guid") },
        title = json.str("title").ifBlank { json.str("name") },
        tvTitle = json.str("tv_title"),
        parentTitle = json.str("parent_title"),
        parentGuid = json.str("parent_guid"),
        type = FntvApi.mediaType(json.str("type")),
        poster = json.str("poster").ifBlank { json.str("posters") },
        stillPath = json.str("still_path"),
        overview = json.str("overview"),
        voteAverage = json.str("vote_average"),
        releaseDate = json.str("release_date").ifBlank { json.str("air_date") },
        isFavorite = json.int("is_favorite") == 1,
        watched = json.int("watched") == 1 || json.int("is_watched") == 1,
        watchedTs = json.int("watched_ts").takeIf { it > 0 } ?: json.int("ts"),
        durationSec = json.int("duration"),
        seasonNumber = json.int("season_number"),
        episodeNumber = json.int("episode_number"),
        numberOfSeasons = json.int("number_of_seasons"),
        numberOfEpisodes = json.int("number_of_episodes"),
        localNumberOfEpisodes = json.int("local_number_of_episodes"),
        localNumberOfSeasons = json.int("local_number_of_seasons"),
        ancestorGuid = json.str("ancestor_guid"),
        ancestorName = json.str("ancestor_name"),
        ancestorCategory = json.str("ancestor_category"),
        singleChildGuid = json.str("single_child_guid"),
        fileName = json.str("file_name"),
        canPlay = json.int("can_play") != 0 || !json.has("can_play"),
        playError = json.str("play_error"),
        resolutions = resolutions,
        audioTypes = audioTypes,
    )
}

private fun parsePlayListItem(json: JSONObject): PlayListItem {
    return PlayListItem(
        guid = json.str("guid"),
        title = json.str("title"),
        tvTitle = json.str("tv_title"),
        parentGuid = json.str("parent_guid"),
        type = FntvApi.mediaType(json.str("type")),
        poster = json.str("poster").ifBlank { json.str("still_path") },
        stillPath = json.str("still_path"),
        tsSec = json.int("ts").takeIf { it > 0 } ?: json.int("watched_ts"),
        durationSec = json.int("duration"),
        seasonNumber = json.int("season_number"),
        episodeNumber = json.int("episode_number"),
        watched = json.int("watched") == 1,
        watchedTs = json.int("watched_ts"),
        ancestorName = json.str("ancestor_name"),
        overview = json.str("overview"),
    )
}

private fun parseVideoStreams(array: JSONArray?): List<VideoTrack> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            add(parseVideoTrack(json))
        }
    }
}

private fun parseVideoTrack(json: JSONObject): VideoTrack = VideoTrack(
    guid = json.str("guid"),
    mediaGuid = json.str("media_guid"),
    title = json.str("title"),
    codecName = json.str("codec_name"),
    width = json.int("width"),
    height = json.int("height"),
    resolutionType = json.str("resolution_type"),
    durationSec = json.int("duration"),
    bitrate = json.long("bps"),
    rotation = json.int("rotation"),
    profile = json.str("profile"),
    bitDepth = json.int("bit_depth"),
    colorRangeType = json.str("color_range_type"),
    colorTransfer = json.str("color_transfer"),
    colorPrimaries = json.str("color_primaries"),
    dvProfile = json.int("dv_profile"),
    wrapper = json.str("wrapper"),
)

private fun parseQualities(array: JSONArray?): List<StreamQuality> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            add(
                StreamQuality(
                    resolution = json.str("resolution"),
                    bitrate = json.long("bitrate"),
                    isM3u8 = json.bool("is_m3u8"),
                    progressive = json.bool("progressive"),
                ),
            )
        }
    }
}

private fun parseAudioStreams(array: JSONArray?): List<AudioTrack> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            add(
                AudioTrack(
                    guid = json.str("guid"),
                    title = json.str("title").ifBlank { json.str("language") },
                    language = json.str("language"),
                    codecName = json.str("codec_name"),
                    channels = json.int("channels"),
                    isDefault = json.int("is_default") == 1 || json.bool("is_default"),
                    mediaGuid = json.str("media_guid"),
                ),
            )
        }
    }
}

private fun parseSubtitleStreams(array: JSONArray?): List<SubtitleTrack> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            add(
                SubtitleTrack(
                    guid = json.str("guid"),
                    title = json.str("title").ifBlank { json.str("language") }.ifBlank { "字幕 ${index + 1}" },
                    language = json.str("language"),
                    format = json.str("format").ifBlank { "srt" },
                    isExternal = json.int("is_external") == 1 || json.bool("is_external"),
                    isBitmap = json.int("is_bitmap") == 1 || json.bool("is_bitmap"),
                ),
            )
        }
    }
}

private fun parseFiles(array: JSONArray?): List<StreamFileInfo> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val json = array.optJSONObject(index) ?: continue
            add(parseFile(json))
        }
    }
}

private fun parseFile(json: JSONObject): StreamFileInfo = StreamFileInfo(
    guid = json.str("guid"),
    path = json.str("path"),
    fileName = json.str("file_name").ifBlank { json.str("fileName") },
    size = json.long("size"),
    canPlay = json.int("can_play") != 0 || !json.has("can_play"),
    playError = json.str("play_error"),
)

private fun ApiEnvelope.toActionResult(fallback: String): ApiActionResult {
    if (success) return ApiActionResult(true)
    val msg = message.ifBlank { fallback }
    return ApiActionResult(false, msg, code)
}

private fun isUnsupportedEndpoint(envelope: ApiEnvelope): Boolean =
    envelope.httpCode == 404 || envelope.httpCode == 405 || envelope.httpCode == 501

private fun parseGuidList(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val raw = array.opt(index)
            val guid = when (raw) {
                is String -> raw
                is JSONObject -> raw.str("guid")
                else -> ""
            }
            if (guid.isNotBlank() && guid !in this) add(guid)
        }
    }
}

private fun parseMediaUserList(array: JSONArray): List<MediaUserInfo> = buildList {
    for (index in 0 until array.length()) {
        val json = array.optJSONObject(index) ?: continue
        val isAdmin = json.bool("is_admin") || json.int("is_admin") == 1
        val mediaDbArray = json.arr("mediadb_list")
        val dbGuids = buildList {
            if (mediaDbArray != null) {
                for (dbIndex in 0 until mediaDbArray.length()) {
                    val item = mediaDbArray.optJSONObject(dbIndex) ?: continue
                    val guid = item.str("guid")
                    if (guid.isNotBlank()) add(guid)
                }
            }
        }
        val dbTitles = buildList {
            if (mediaDbArray != null) {
                for (dbIndex in 0 until mediaDbArray.length()) {
                    val item = mediaDbArray.optJSONObject(dbIndex) ?: continue
                    val title = item.str("title").ifBlank { item.str("name") }
                    if (title.isNotBlank()) add(title)
                }
            }
        }
        val sourceName = run {
            val sources = json.arr("sources")
            var fallback = ""
            if (sources != null) {
                for (sourceIndex in 0 until sources.length()) {
                    val source = sources.optJSONObject(sourceIndex) ?: continue
                    val name = source.str("source_name").ifBlank { source.str("name") }
                    if (name.isBlank()) continue
                    if (source.str("source").equals("Trim-NAS", ignoreCase = true)) {
                        fallback = name
                        break
                    }
                    if (fallback.isBlank()) fallback = name
                }
            }
            fallback
        }
        add(
            MediaUserInfo(
                guid = json.str("guid"),
                username = json.str("username").ifBlank { json.str("account") },
                nickname = json.str("nickname"),
                isAdmin = isAdmin,
                isBanned = json.bool("is_banned") || json.int("is_banned") == 1,
                bannedUntil = json.long("banned_until"),
                mediaPermission = if (json.has("media_permission")) {
                    json.int("media_permission")
                } else if (isAdmin) {
                    MediaUserInfo.PERMISSION_ALL
                } else {
                    MediaUserInfo.PERMISSION_NONE
                },
                mediaDbGuids = dbGuids,
                mediaDbTitles = dbTitles,
                sourceName = sourceName,
                lastLoginTimeSec = json.long("last_login_time"),
            ),
        )
    }
}

private fun parseAdminMediaLibrary(json: JSONObject): AdminMediaLibrary {
    val dirs = buildList {
        val array = json.arr("dir_list")
        if (array != null) {
            for (index in 0 until array.length()) {
                val path = array.optString(index).trim()
                if (path.isNotBlank()) add(path)
            }
        } else {
            val single = json.str("dir").trim()
            if (single.isNotBlank()) add(single)
        }
    }
    val posters = buildList {
        val array = json.arr("posters")
        if (array != null) {
            for (index in 0 until array.length()) {
                val poster = array.optString(index).trim()
                if (poster.isNotBlank()) add(poster)
            }
        }
    }
    val language = json.str("lan").ifBlank { json.str("language") }.ifBlank { "zh-CN" }
    return AdminMediaLibrary(
        guid = json.str("guid"),
        name = json.str("name").ifBlank { json.str("title") },
        category = json.str("category").ifBlank { "Movie" },
        dirList = dirs,
        language = language,
        includeAdult = json.bool("include_adult"),
        autoScrapSubtitle = if (json.has("auto_scrap_subtitle")) json.bool("auto_scrap_subtitle") else true,
        subtitleLanguage = json.str("subtitle_lan").ifBlank { language },
        preferLocalNfo = if (json.has("prefer_local_nfo")) json.bool("prefer_local_nfo") else true,
        skipFileSize = if (json.has("skip_filesize")) json.int("skip_filesize") else 0,
        autoProgressThumb = if (json.has("auto_progress_thumb")) json.bool("auto_progress_thumb") else true,
        viewType = json.int("view_type"),
        poster = json.str("poster"),
        posters = posters,
        posterType = json.int("poster_type"),
        refreshDisabled = json.bool("refresh_disabled"),
        rawJson = json.toString(),
    )
}

private fun buildAdminLibraryBody(
    library: AdminMediaLibrary,
    includeGuid: Boolean,
): JSONObject {
    val body = JSONObject()
        .put("name", library.name.trim())
        .put("category", library.category)
        .put("dir_list", JSONArray(library.dirList))
        .put("lan", library.language)
        .put("include_adult", library.includeAdult)
        .put("skip_filesize", library.skipFileSize)
        .put("auto_progress_thumb", if (library.autoProgressThumb) 1 else 0)
        .put("prefer_local_nfo", if (library.preferLocalNfo) 1 else 0)
        .put("view_type", library.viewType)
        .put("subtitle_lan", library.subtitleLanguage)
        .put("auto_scrap_subtitle", if (library.autoScrapSubtitle) 1 else 0)
    if (includeGuid) body.put("guid", library.guid)
    return body
}

private fun parseMediaServerInfo(data: JSONObject): MediaServerInfo {
    val supported = buildList {
        val array = data.arr("supported_languages")
        if (array != null) {
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotBlank() && value !in this) add(value)
            }
        }
    }.ifEmpty { listOf("zh-CN") }
    val language = data.str("lan").ifBlank { data.str("language") }.ifBlank { supported.first() }
    return MediaServerInfo(
        guid = data.str("guid"),
        name = data.str("name"),
        language = language,
        supportedLanguages = supported,
        defaultLanguage = data.str("default_language").ifBlank { language },
        gpuAcc = if (data.has("gpu_acc")) data.bool("gpu_acc") || data.int("gpu_acc") == 1 else true,
        gpuPrefer = data.int("gpu_prefer").takeIf { it > 0 } ?: 1,
        cpuAllowDecoding = if (data.has("cpu_allow_decoding")) {
            data.bool("cpu_allow_decoding") || data.int("cpu_allow_decoding") == 1
        } else {
            true
        },
        directLinkEnable = if (data.has("direct_link_enable")) {
            data.bool("direct_link_enable") || data.int("direct_link_enable") == 1
        } else {
            true
        },
        directLinkAllowedLevel = data.int("direct_link_allowed_level"),
        fileMonitor = data.bool("file_monitor") || data.int("file_monitor") == 1,
        metaDir = data.str("meta_dir"),
        metaDirVolIndex = data.int("meta_dir_vol_index"),
        cacheDir = data.str("mediasrv_cache_dir"),
        cacheVolIndex = data.int("mediasrv_cache_vol_index"),
        region = data.str("region"),
        rawJson = data.toString(),
    )
}

private fun taskTitle(name: String, type: String): String = when {
    name == "scrap-item" || type == "TaskItemScrap" -> "刮削媒体库"
    name == "extra-subtitle" || type == "TaskSubtitleExtra" -> "提取内置字幕"
    else -> ""
}

private fun taskDescription(name: String, type: String): String = when {
    name == "scrap-item" || type == "TaskItemScrap" ->
        "自动扫描媒体库并匹配影片元数据、海报与演员信息"
    name == "extra-subtitle" || type == "TaskSubtitleExtra" ->
        "自动提取媒体文件的内置字幕，供播放时直接选择使用"
    else -> ""
}
