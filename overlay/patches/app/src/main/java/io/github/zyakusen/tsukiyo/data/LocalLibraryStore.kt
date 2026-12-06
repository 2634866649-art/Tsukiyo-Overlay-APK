package io.github.zyakusen.tsukiyo.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class LocalWork(
    val id: Long,
    val title: String,
    val coverPath: String?,
    val createdAt: Long
)

data class LocalMedia(
    val id: String,
    val workId: Long,
    val title: String,
    val path: String,
    val type: String,
    val durationMs: Long,
    // 音频可显式关联本作品中的字幕；旧数据缺少此字段时自动视为未关联。
    val subtitleId: String? = null
)

/**
 * 本地作品目录。媒体文件复制到应用私有目录，元数据存于 SharedPreferences；
 * 不占用网络下载表，不触发下载队列/重试/导出逻辑。
 */
object LocalLibraryStore {
    private const val PREFS = "local_library_v1"
    private const val WORKS = "works"
    private const val MEDIA = "media"

    fun loadWorks(context: Context): List<LocalWork> = runCatching {
        val array = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(WORKS, "[]")
            ?.let(::JSONArray) ?: JSONArray()
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { o ->
                LocalWork(o.getLong("id"), o.getString("title"), o.optString("cover").takeIf(String::isNotBlank), o.optLong("created"))
            }
        }.sortedByDescending { it.createdAt }
    }.getOrDefault(emptyList())

    fun loadMedia(context: Context): List<LocalMedia> = runCatching {
        val array = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(MEDIA, "[]")
            ?.let(::JSONArray) ?: JSONArray()
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { o ->
                LocalMedia(o.getString("id"), o.getLong("work"), o.getString("title"), o.getString("path"), o.getString("type"), o.optLong("duration"), o.optString("subtitleId").takeIf(String::isNotBlank))
            }
        }
    }.getOrDefault(emptyList())

    fun save(context: Context, works: List<LocalWork>, media: List<LocalMedia>) {
        val workArray = JSONArray().apply {
            works.forEach { w ->
                put(JSONObject().put("id", w.id).put("title", w.title).put("cover", w.coverPath ?: "").put("created", w.createdAt))
            }
        }
        val mediaArray = JSONArray().apply {
            media.forEach { m ->
                put(JSONObject().put("id", m.id).put("work", m.workId).put("title", m.title)
                    .put("path", m.path).put("type", m.type).put("duration", m.durationMs).put("subtitleId", m.subtitleId ?: ""))
            }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(WORKS, workArray.toString()).putString(MEDIA, mediaArray.toString()).apply()
    }
}
