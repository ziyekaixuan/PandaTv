package app.panda.tv.tvbox

/** Curated from best-fan/iptv-sources, iptv-org/iptv and suxuang/myIPTV. Keep IDs stable across updates. */
internal object CctvChannels {
    const val ID = "builtin-cctv"
    private val stations = listOf(
        "综合" to "综合资讯", "财经" to "综合资讯", "综艺" to "影视文艺", "中文国际" to "综合资讯",
        "体育" to "体育赛事", "电影" to "影视文艺", "国防军事" to "综合资讯", "电视剧" to "影视文艺",
        "纪录" to "科教人文", "科教" to "科教人文", "戏曲" to "影视文艺", "社会与法" to "综合资讯",
        "新闻" to "综合资讯", "少儿" to "科教人文", "音乐" to "影视文艺", "奥林匹克" to "体育赛事",
        "农业农村" to "科教人文",
    )
    private val secondFeed = setOf(5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 17)

    private val national = stations.mapIndexed { index, (name, group) ->
        val number = index + 1
        val lines = buildList {
            if (number !in setOf(5, 6, 16)) {
                val path = "G_CCTV-$number-HQ"
                add(LiveStreamLine("http://shangyan-livod-cdn.cmsrict.com/gitv_live/$path/$path.m3u8", "高清"))
            }
            if (number in secondFeed) {
                add(LiveStreamLine("http://122.136.195.178:8085/hls/$number/index.m3u8", "高码率"))
            }
        }
        val guideId = when (number) {
            9 -> "cctvjilu"
            14 -> "cctvchild"
            else -> "cctv$number"
        }
        LiveChannel("cctv-$number", "CCTV-$number $name", group, number = number, tvgId = guideId, lines = lines)
    }

    // Only numbered CCTV stations participate in the national schedule request.
    val guideIds = national.map { it.tvgId }

    // The channel name identifies the programme. The line label describes the distributed stream.
    private val specialty = listOf(
        LiveChannel("cctv-4k", "CCTV-4K", "央视特色", lines = listOf(
            LiveStreamLine("http://107.150.60.122/live/cctv4k.m3u8", "1080p"),
            LiveStreamLine("http://198.204.228.26/live/cctv4k.m3u8", "1080p"),
        )),
        LiveChannel("cctv-8k", "CCTV-8K", "央视特色", lines = listOf(
            LiveStreamLine("http://192.151.150.154/live/cctv8k.m3u8", "1080p"),
        )),
    )

    private fun satelliteLine(code: String): LiveStreamLine {
        val path = "G_$code-HQ"
        return LiveStreamLine("https://shangyan-livod-cdn.cmsrict.com/gitv_live/$path/$path.m3u8", "1080p")
    }

    private val local4k = listOf(
        LiveChannel("jiangsu", "江苏卫视", "地方 4K", lines = listOf(
            LiveStreamLine("http://8.138.7.223/tv/jsws4k.php", "4K", forceHls = true),
        )),
        LiveChannel("guizhou", "贵州卫视", "地方 4K", lines = listOf(
            LiveStreamLine("https://gc6b9g2jvpee.gzstv.com/live/20261203zbtest_4K.m3u8", "4K"),
            satelliteLine("GUIZHOU"),
        )),
        LiveChannel("hebei-4k", "河北 4K", "地方 4K", lines = listOf(
            LiveStreamLine("https://event.pull.hebtv.com/live/live101.m3u8", "4K"),
        )),
        LiveChannel("suzhou-4k", "苏州 4K", "地方 4K", lines = listOf(
            LiveStreamLine("https://tylive.kan0512.com/norecord/csztv4k_4k.m3u8", "4K"),
            LiveStreamLine("https://live-auth.51kandianshi.com/szgd/csztv4k_hd.m3u8", "720p"),
        )),
    )

    private val satellites = listOf(
        "beijing" to "北京", "hunan" to "湖南", "zhejiang" to "浙江", "shenzhen" to "深圳",
        "anhui" to "安徽", "shandong" to "山东", "tianjin" to "天津", "hubei" to "湖北",
        "jiangxi" to "江西", "heilongjiang" to "黑龙江", "jilin" to "吉林", "shanxi" to "山西",
        "hainan" to "海南",
    ).map { (id, name) ->
        LiveChannel(id, "${name}卫视", "卫视频道", lines = listOf(satelliteLine(id.uppercase())))
    } + listOf(
        LiveChannel("dongfang", "东方卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://bp-resource-dfl.bestv.cn/155/3/video.m3u8", "1080p"),
            LiveStreamLine("http://bp-resource-dfl.bestv.cn/148/3/video.m3u8", "1080p"),
        )),
        LiveChannel("sichuan", "四川卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://45.192.97.170:8880/play/265899.m3u8", "1080p"),
            LiveStreamLine("http://107.150.60.122/live/scwshd.m3u8", "高清"),
        )),
        LiveChannel("liaoning", "辽宁卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://45.192.97.170:8880/play/265896.m3u8", "1080p"),
            LiveStreamLine("http://107.150.60.122/live/lnwshd.m3u8", "高清"),
        )),
        LiveChannel("henan", "河南卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://27.129.145.110:4433/hls/33/index.m3u8", "1080p"),
        )),
        LiveChannel("yunnan", "云南卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://shangyan-livod-cdn.cmsrict.com/gitv_live/G_YUNNAN-HQ/G_YUNNAN-HQ.m3u8", "1080p"),
        )),
        LiveChannel("hebei", "河北卫视", "卫视频道", lines = listOf(
            LiveStreamLine("http://event.pull.hebtv.com/jishi/weishi_tingyun.m3u8", "540p"),
        )),
    )

    val playlist = LivePlaylistParser.fromChannels(national + specialty + local4k + satellites, "builtin")
    val source = LiveSourceEntry(ID, "央视与地方台", kind = "builtin", channelCount = playlist.channelCount,
        groupCount = playlist.groupCount, updatedAt = 0L)
}
