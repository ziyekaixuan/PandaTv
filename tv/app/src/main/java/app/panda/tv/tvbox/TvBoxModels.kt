package app.panda.tv.tvbox

data class TvBoxSubRoute(
    val name: String,
    val url: String,
)

data class TvBoxRouteEntry(
    val id: String,
    val name: String,
    val url: String,
    val rawJson: String? = null,
    val isMultiRepo: Boolean = false,
    val subRoutes: List<TvBoxSubRoute> = emptyList(),
    val activeSubRouteUrl: String? = null,
    val siteCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    val vodOnly: Boolean = false,
    val vodChildJson: String? = null,
    val enabled: Boolean = false,
) {
    fun effectiveUrl(): String = if (isMultiRepo && !activeSubRouteUrl.isNullOrBlank()) activeSubRouteUrl else url
}

data class TvBoxSite(
    val key: String,
    val name: String,
    val type: Int, // 0 = XML CMS, 1 = JSON CMS, 3 = Spider JAR/JS, 4 = Remote HTTP Spider
    val api: String,
    val searchable: Boolean = true,
    val quickSearch: Boolean = true,
    val filterable: Boolean = false,
    val ext: String = "",
    val jar: String = "",
    val playerType: Int = 0,
    val headers: Map<String, String> = emptyMap(),
    val vodOnly: Boolean = false,
    val crawlerKey: String = key,
)

data class TvBoxParse(
    val name: String,
    val type: Int,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val ext: Map<String, Any?> = emptyMap(),
)

data class TvBoxHostHeader(
    val host: String,
    val headers: Map<String, String>,
)

data class TvBoxConfig(
    val sourceUrl: String,
    val spider: String = "",
    val spiderMd5: String = "",
    val wallpaper: String = "",
    val logo: String = "",
    val danmaku: String = "",
    val sites: List<TvBoxSite> = emptyList(),
    val parses: List<TvBoxParse> = emptyList(),
    val hostHeaders: List<TvBoxHostHeader> = emptyList(),
    val lives: List<TvBoxLiveSpec> = emptyList(),
    val pluginScope: String = sourceUrl,
    val vodOnly: Boolean = false,
    val flags: List<String> = emptyList(),
)

sealed class ParsedTvBoxPayload {
    data class MultiRepo(val subRoutes: List<TvBoxSubRoute>) : ParsedTvBoxPayload()
    data class SingleConfig(val config: TvBoxConfig) : ParsedTvBoxPayload()
    data class LiveOnly(val lives: List<TvBoxLiveSpec>) : ParsedTvBoxPayload()
}

data class TvBoxCategory(
    val id: String,
    val name: String,
)

/** Outcome of one smart import: a VOD route, a live source, or both from a full TVBox config. */
data class TvBoxImportResult(
    val route: TvBoxRouteEntry? = null,
    val liveSource: LiveSourceEntry? = null,
    val channelCount: Int = 0,
    val groupCount: Int = 0,
    val warning: String? = null,
) {
    val hasRoute: Boolean get() = route != null
    val hasLive: Boolean get() = liveSource != null
}

data class TvBoxVod(
    val id: String,
    val name: String,
    val pic: String = "",
    val remarks: String = "",
    val year: String = "",
    val area: String = "",
    val typeName: String = "",
    val content: String = "",
    val actor: String = "",
    val director: String = "",
    val playFrom: String = "",
    val playUrl: String = "",
    val tag: String = "",
    val siteKey: String = "",
    val doubanId: String = "",
    val vodClass: String = "",
)

data class TvBoxHomeResult(
    val categories: List<TvBoxCategory>,
    val items: List<TvBoxVod>,
)

data class TvBoxPlayLine(
    val flag: String,
    val episodes: List<TvBoxPlayEpisode>,
)

data class TvBoxPlayEpisode(
    val name: String,
    val url: String,
)

data class TvBoxPlayResult(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val parse: Boolean = false,
    val jx: Boolean = false,
    val danmaku: String = "",
    val format: String = "",
)

enum class CloudDriveProvider(
    val id: String,
    val displayName: String,
    val credentialKind: String,
    val supportsQrLogin: Boolean,
    val spiderFileNames: List<String>,
) {
    QUARK("quark", "夸克网盘", "Cookie", true, listOf("quark_cookie.txt", "quark.txt", ".quark")),
    UC("uc", "UC网盘", "Cookie", true, listOf("uc_cookie.txt", "uc.txt", ".uc")),
    ALIPAN("alipan", "阿里云盘", "Refresh Token", true, listOf("token.txt", "ali_token.txt", "alipan_token.txt", ".aliyun")),
    PAN115("pan115", "115网盘", "Cookie", true, listOf("115_cookie.txt", "115.txt", ".115")),
    BAIDU("baidu", "百度网盘", "Cookie", false, listOf("baidu_cookie.txt", "baidu.txt", ".baidu")),
    TIANYI("tianyi", "天翼云盘", "Cookie", false, listOf("tianyi_cookie.txt", "189_cookie.txt", ".tianyi")),
    PAN123("pan123", "123云盘", "账号与密码（JSON：account、password）", false, listOf("123_cookie.txt", "pan123.txt", ".123")),
    PIKPAK("pikpak", "PikPak", "Token / 账号", false, listOf("pikpak.txt", ".pikpak")),
    MOBILE("mobile", "移动云盘", "Cookie / Authorization", false, listOf("yd_cookie.txt", "mobile_cookie.txt", ".mobile"));

    companion object {
        fun fromId(id: String?): CloudDriveProvider? = values().firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class CloudDriveAccount(
    val provider: CloudDriveProvider,
    val credential: String,
    val userName: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun maskedCredential(): String {
        val clean = credential.trim()
        if (clean.length <= 12) return "••••••••"
        return "${clean.take(6)}••••••${clean.takeLast(4)}"
    }
}
