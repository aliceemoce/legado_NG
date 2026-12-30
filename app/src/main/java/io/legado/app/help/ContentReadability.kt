package io.legado.app.help

object ContentReadability {
    private val failurePrefixes = listOf(
        "获取正文失败",
        "加载正文失败",
        "正文获取失败"
    )

    private val verificationMarkers = listOf(
        "正在进行安全验证",
        "正在验证您不是自动程序",
        "防护恶意自动程序",
        "cf-chl",
        "challenge-platform",
        "Checking your browser",
        "Just a moment..."
    )

    private val shortContentPlaceholders = listOf(
        "本书已经下架", "本书已下架", "该书已下架", "书籍已下架",
        "章节已下架", "章节内容已下架", "本站已下架",
        "内容已被删除", "章节已被删除", "内容不存在", "章节不存在",
        "请登录后使用", "请登录后阅读", "登录后即可阅读",
        "请购买本章", "购买后阅读", "购买本章", "解锁本章", "订阅本章",
        "VIP章节", "付费章节", "正在手打中", "内容更新中", "请稍后重试",
        "章节错误", "举报章节",
        "请稍候", "正在验证", "安全验证", "人机验证", "访问验证",
        "请输入验证码", "输入验证码", "图片验证码", "滑动验证", "点击验证",
        "验证您不是自动程序", "防护恶意自动程序", "检查您的浏览器",
        "请求过于频繁", "访问受限", "Access Denied", "Just a moment",
        "Checking your browser", "Cloudflare", "cf-chl", "challenge-platform"
    )

    fun isFailureOrPlaceholder(content: String): Boolean {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return true
        if (failurePrefixes.any { trimmed.startsWith(it) }) return true
        val compact = trimmed.filterNot { it.isWhitespace() }
        if (verificationMarkers.any { compact.contains(it, ignoreCase = true) }) return true
        if (compact.length < 400) {
            return shortContentPlaceholders.any { compact.contains(it, ignoreCase = true) }
        }
        return false
    }

    fun isReadable(content: String): Boolean {
        if (isFailureOrPlaceholder(content)) return false
        val compact = content.trim().filterNot { it.isWhitespace() }
        if (compact.length < 100) return false
        if (compact.count { it.isLetterOrDigit() } < 80) return false
        return true
    }
}
