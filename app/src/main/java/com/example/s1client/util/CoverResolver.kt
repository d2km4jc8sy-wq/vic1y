package com.example.s1client.util

import android.util.Log
import com.example.s1client.data.api.RetrofitClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request

/**
 * 瀑布流封面图解析 —— **本项目的差异化功能**。
 *
 * ## 为什么需要它
 * Discuz 的 `forumdisplay` 接口**不返回** `attachmentImagePreviewList` 的内容
 * （实测 fid=6 前 8 条：`attachment=2` 有附件，但 `attachmentImagePreviewList` 全是空数组），
 * 所以首页瀑布流拿不到封面 URL。开源 s1er 干脆不做列表封面图。
 * 我们决定做 —— 数据源只能走帖子详情 HTML 的首楼第一张内容图。
 *
 * ## 实现要点
 * - **限流**：一屏 6~10 张卡同时解析会打爆服务端，用 [Semaphore] 控制并发（默认 3）；
 * - **缓存**：tid → URL 内存缓存，翻页回来不重复请求；
 * - **抠图过滤**：排除头像 / 表情 / 公共图标 / 勋章，只认附件图或站外图，
 *   否则首页会冒出满屏的表情和图标；
 * - **失败静默**：任何异常都返回 null，卡片退回纯文字样式，不弹错不卡列表。
 */
object CoverResolver {

    private const val TAG = "S1Cover"

    /** 同时最多几个解析任务（服务端友好 + 不给用户网络添堵） */
    private const val MAX_CONCURRENT = 3

    private val gate = Semaphore(MAX_CONCURRENT)

    /** tid -> 封面 URL；null 表示"已确认这张帖没有可用图"，也要缓存，避免反复请求 */
    private val cache = HashMap<String, String?>()

    /** 正在解析中的 tid，避免同屏重复入队 */
    private val inFlight = HashSet<String>()

    /** 不需要再解析的 tid 集合（已出结果的） */
    private val done = HashSet<String>()

    /**
     * 取某个帖子的封面图 URL。
     * @return 图片绝对 URL；无图 / 解析失败返回 null
     */
    suspend fun resolve(tid: String): String? {
        if (tid.isBlank()) return null
        synchronized(cache) {
            if (cache.containsKey(tid)) return cache[tid]
            if (!inFlight.add(tid)) return null   // 已在解析，先返回 null
        }
        return try {
            gate.withPermit { fetchFirstImage(tid) }
                .also { url -> synchronized(cache) { cache[tid] = url } }
        } catch (e: Exception) {
            Log.w(TAG, "resolve tid=$tid failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            synchronized(cache) { inFlight.remove(tid) }
        }
    }

    /** 批量解析（供"预取下一屏"用） */
    suspend fun resolveAll(tids: List<String>): Map<String, String?> = coroutineScope {
        tids.filter { it.isNotBlank() }
            .map { tid -> async(Dispatchers.IO) { tid to resolve(tid) } }
            .awaitAll()
            .toMap()
    }

    /** 已经拿到结果的 tid（含"确认无图"），供 UI 判断要不要显示占位 */
    fun isResolved(tid: String): Boolean = synchronized(cache) { cache.containsKey(tid) }

    fun cached(tid: String): String? = synchronized(cache) { cache[tid] }

    fun clear() = synchronized(cache) { cache.clear(); done.clear() }

    /**
     * 请求帖子详情 HTML，抠出第一张可用的内容图。
     * 用 `mobile=no` 拿 PC 版 —— 移动版会把图片裁成缩略图，PC 版保留原图 URL。
     */
    private suspend fun fetchFirstImage(tid: String): String? = withIo {
        val req = Request.Builder()
            .url("https://stage1st.com/2b/forum.php?mod=viewthread&tid=$tid&page=1&mobile=no")
            .header("Referer", "https://stage1st.com/2b/forum.php")
            .build()
        RetrofitClient.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withIo null
            val html = resp.body?.string().orEmpty()
            val picked = pickFirstContentImage(html)
            if (picked == null) {
                // 诊断：只在 debug 日志可见；不打印页面内容
                Log.d(TAG, "no cover tid=$tid htmlLen=${html.length} imgTags=${Regex("<img", RegexOption.IGNORE_CASE).findAll(html).count()}")
            }
            picked
        }
    }

    /**
     * 从 HTML 里挑第一张"内容图"。
     * 排除项（这些在首页当封面会非常丑）：
     *   - `static/image/smiley/` 表情
     *   - `static/image/common/` 公共图标（箭头、勋章、装饰）
     *   - `static/image/magic/` 魔法道具
     *   - 头像（class="avatar" / avatars 域名）
     * 保留项：`data/attachment/` 附件图、`uc_server/avatar` 之外的站外图。
     *
     * 2026-12-21 修复：Discuz 附件图是懒加载的，真实地址在 `zoomfile` / `file` /
     * `data-original` / `data-src` 上，而 `src` 只是 `common/none.gif` 占位图。
     * 旧实现只看 `src`，占位图被公共图标规则排除 → 首页解析出的封面几乎全是"无图"。
     * 现在按 懒加载真实地址 > src 的顺序逐个候选属性尝试。
     */
    internal fun pickFirstContentImage(html: String): String? {
        if (html.isBlank()) return null
        val imgTagRe = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
        val attrRe = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
        for (tagMatch in imgTagRe.findAll(html)) {
            val tag = tagMatch.value
            val whole = tag.lowercase()
            // 整标签是头像（class="avatar" / avatar 域名 / uc_server）→ 整张跳过
            if (whole.contains("avatar") || whole.contains("uc_server")) continue
            val attrs = HashMap<String, String>()
            for (m in attrRe.findAll(tag.substring(4))) {
                val name = m.groupValues[1].lowercase()
                val value = m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value.orEmpty()
                attrs[name] = value
            }
            // 优先取懒加载真实地址；都取不到时再退回 src
            val candidates = listOf("zoomfile", "file", "data-original", "data-src", "src")
            for (attr in candidates) {
                val src = attrs[attr]?.trim().orEmpty()
                if (src.isEmpty()) continue
                // 同时覆盖站内相对路径 static/image/... 与 CDN 绝对地址 static.stage1st.com/image/...
                if (src.contains("image/smiley")) continue
                if (src.contains("image/common")) continue
                if (src.contains("image/magic")) continue
                if (src.contains("avatar")) continue
                if (src.startsWith("data:image")) continue          // 内联 base64 占位
                if (src.startsWith("//")) continue
                // 附件图或真正的站外图
                val ok = src.startsWith("data/attachment") ||
                    src.startsWith("http://") || src.startsWith("https://")
                if (!ok) continue
                if (src.startsWith("http")) return src
                // Discuz 附件图站内相对路径 data/attachment/forum/... 的 403 直链在站内不可用，
                // 实际文件走图床 CDN：https://img.stage1st.com/forum/...（2026-12-21 实测：
                // stage1st.com/2b/data/attachment/... 返回 403；详情页缓存的封面都是 img.stage1st.com）
                if (src.startsWith("data/attachment/")) {
                    return "https://img.stage1st.com/" + src.removePrefix("data/attachment/")
                }
                return "https://img.stage1st.com/$src"
            }
        }
        return null
    }

    private suspend inline fun <T> withIo(crossinline block: () -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
}
