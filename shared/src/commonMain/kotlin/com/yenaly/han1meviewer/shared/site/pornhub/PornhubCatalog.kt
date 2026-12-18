package com.yenaly.han1meviewer.shared.site.pornhub

import com.yenaly.han1meviewer.shared.site.SiteDomainOption

/** One Pornhub browse category; [id] is the `c=` query value on `/video`. */
data class PornhubCategory(val id: Int, val title: String) {
    /** Value handed to `SearchParams.genre` (also the part after `|` in a home section key). */
    val genre: String get() = "c:$id"
}

/** One Pornhub sort order; [code] is the `o=` query value on `/video`. */
data class PornhubSort(val code: String, val title: String) {
    val genre: String get() = if (code == "mr") "featured" else "sort:$code"
}

/**
 * Static Pornhub catalog, verified against cn.pornhub.com on 2026-12-17
 * (mobile Safari UA, guest session):
 * - `/categories` listed 96 categories; the long-standing plugin catalog has
 *   95. Five plugin categories (37/36/30/5/68) no longer appear on
 *   `/categories` but `/video?c=<id>` still serves them (37 redirects to
 *   `/categories/teen`), and six live categories (572/761/712/532/722/612)
 *   are new. [categories] is the union: 101 entries, Chinese titles from the
 *   plugin catalog where available.
 * - Sorts: default featured (`/video`, `o=mr`) plus cm/mv/tr/ht/lg links on
 *   `/video`. Keyword search only accepts o=mr/mv/tr/lg (o=ht and o=cm 404).
 */
object PornhubCatalog {
    const val DEFAULT_BASE_URL = "https://cn.pornhub.com"

    /**
     * Domains from the existing Pornhub sources' permissions. cn is the
     * Chinese site and the default; www/root geo-redirect to a language
     * subdomain, which the shared client's cross-origin guard may reject, so
     * they are fallbacks for the domain picker, not silent retries.
     */
    val domains: List<SiteDomainOption> = listOf(
        SiteDomainOption(DEFAULT_BASE_URL, "cn.pornhub.com（中文）"),
        SiteDomainOption("https://www.pornhub.com", "www.pornhub.com"),
        SiteDomainOption("https://pornhub.com", "pornhub.com"),
    )

    val sorts: List<PornhubSort> = listOf(
        PornhubSort("mr", "最新精选"),
        PornhubSort("cm", "最新"),
        PornhubSort("mv", "最多次观看"),
        PornhubSort("tr", "最高分"),
        PornhubSort("ht", "最热门"),
        PornhubSort("lg", "最长"),
    )

    val categories: List<PornhubCategory> = listOf(
        PornhubCategory(28, "熟女"),
        PornhubCategory(37, "青春少女 (18-25)"),
        PornhubCategory(29, "熟妇"),
        PornhubCategory(17, "黑人"),
        PornhubCategory(35, "肛交"),
        PornhubCategory(181, "忘年恋 (18+)"),
        PornhubCategory(27, "女同"),
        PornhubCategory(65, "三人行"),
        PornhubCategory(111, "日本"),
        PornhubCategory(36, "动漫"),
        PornhubCategory(8, "大胸"),
        PornhubCategory(24, "户外"),
        PornhubCategory(86, "卡通"),
        PornhubCategory(10, "捆绑"),
        PornhubCategory(15, "内射"),
        PornhubCategory(80, "群交"),
        PornhubCategory(7, "大屌"),
        PornhubCategory(22, "自慰"),
        PornhubCategory(69, "潮吹"),
        PornhubCategory(6, "丰满"),
        PornhubCategory(492, "单人女优"),
        PornhubCategory(30, "女优"),
        PornhubCategory(115, "独家"),
        PornhubCategory(25, "跨种族"),
        PornhubCategory(59, "小胸"),
        PornhubCategory(105, "60帧"),
        PornhubCategory(3, "素人"),
        PornhubCategory(98, "阿拉伯"),
        PornhubCategory(1, "亚洲"),
        PornhubCategory(5, "美女"),
        PornhubCategory(89, "保姆 (18+)"),
        PornhubCategory(141, "幕后花絮"),
        PornhubCategory(4, "大屁股"),
        PornhubCategory(76, "双性恋男"),
        PornhubCategory(9, "金发"),
        PornhubCategory(13, "口交"),
        PornhubCategory(102, "巴西"),
        PornhubCategory(96, "英国"),
        PornhubCategory(11, "褐发"),
        PornhubCategory(14, "颜射"),
        PornhubCategory(90, "试镜"),
        PornhubCategory(12, "明星"),
        PornhubCategory(732, "字幕"),
        PornhubCategory(68, "大学生 (18+)"),
        PornhubCategory(57, "精选合集"),
        PornhubCategory(241, "角色扮演"),
        PornhubCategory(242, "绿帽"),
        PornhubCategory(16, "射精"),
        PornhubCategory(100, "捷克"),
        PornhubCategory(72, "双插"),
        PornhubCategory(55, "欧洲"),
        PornhubCategory(93, "恋足"),
        PornhubCategory(502, "女性高潮"),
        PornhubCategory(18, "恋物癖"),
        PornhubCategory(592, "指交"),
        PornhubCategory(19, "拳交"),
        PornhubCategory(94, "法国"),
        PornhubCategory(32, "搞笑"),
        PornhubCategory(881, "游戏"),
        PornhubCategory(95, "德国"),
        PornhubCategory(20, "手交"),
        PornhubCategory(21, "硬核"),
        PornhubCategory(101, "印度"),
        PornhubCategory(97, "意大利"),
        PornhubCategory(103, "韩国"),
        PornhubCategory(26, "拉丁裔"),
        PornhubCategory(78, "按摩"),
        PornhubCategory(512, "肌肉男"),
        PornhubCategory(121, "音乐"),
        PornhubCategory(2, "群交派对"),
        PornhubCategory(201, "恶搞"),
        PornhubCategory(53, "派对"),
        PornhubCategory(211, "撒尿"),
        PornhubCategory(891, "播客"),
        PornhubCategory(41, "第一视角"),
        PornhubCategory(131, "舔阴"),
        PornhubCategory(31, "实拍"),
        PornhubCategory(42, "红发"),
        PornhubCategory(81, "情境扮演"),
        PornhubCategory(522, "浪漫"),
        PornhubCategory(67, "粗暴性爱"),
        PornhubCategory(99, "俄罗斯"),
        PornhubCategory(88, "校园 (18+)"),
        PornhubCategory(91, "抽烟"),
        PornhubCategory(92, "单人男优"),
        PornhubCategory(444, "继亲幻想"),
        PornhubCategory(542, "假阳具"),
        PornhubCategory(33, "脱衣舞"),
        PornhubCategory(562, "纹身女"),
        PornhubCategory(23, "情趣玩具"),
        PornhubCategory(138, "认证素人"),
        PornhubCategory(482, "认证情侣"),
        PornhubCategory(139, "认证模特"),
        PornhubCategory(43, "复古"),
        PornhubCategory(61, "直播"),
        PornhubCategory(572, "Trans With Girl"),
        PornhubCategory(761, "FFM"),
        PornhubCategory(712, "Uncensored"),
        PornhubCategory(532, "Scissoring"),
        PornhubCategory(722, "Uncensored 2"),
        PornhubCategory(612, "360°"),
    )

    fun categoryById(id: Int): PornhubCategory? = categories.firstOrNull { it.id == id }

    fun categoryByTitle(title: String): PornhubCategory? =
        categories.firstOrNull { it.title == title.trim() }
}
