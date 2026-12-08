package com.halna.voicediary.data

/**
 * Translates raw technical exception messages / HTTP codes into clear, human-friendly Chinese guidance.
 * Raw technical codes and stack traces are kept exclusively in AppDebugLog (临时调试日志).
 */
object ErrorTranslator {

    fun toFriendlyMessage(raw: String?, throwable: Throwable? = null): String {
        val combined = buildString {
            if (!raw.isNullOrBlank()) append(raw).append(' ')
            if (throwable != null) {
                append(throwable.javaClass.simpleName).append(' ')
                if (!throwable.message.isNullOrBlank()) append(throwable.message)
            }
        }.trim()
        if (combined.isBlank()) return "操作未能完成，请稍后重试（可在设置 → 临时调试日志查看详情）"

        val low = combined.lowercase()

        return when {
            // Audio / text-only item
            low.contains("audio not found") ||
                low.contains("404") && (low.contains("audio") || low.contains("音频") || low.contains("播放")) ||
                low.contains("未找到该录音文件") ->
                "这条记录是纯文字补录或音频已清理，没有可播放的音频文件。"

            // Pairing specific errors (keep clear Chinese server guidance)
            low.contains("配对码不存在") || low.contains("已过期") ->
                "配对码已过期或不存在，请在电脑端重新生成一个新的 4 位配对码。"
            low.contains("输错次数过多") || low.contains("429") ->
                "尝试次数过多，当前配对码已自动作废，请在电脑端重新生成。"
            low.contains("配对码错误") -> {
                val clean = stripTechPrefix(raw ?: combined)
                if (clean.contains("还剩")) clean else "配对码不对，请核对电脑端显示的 4 位数字。"
            }

            // Auth & encryption mismatch
            low.contains("401") || low.contains("unauthorized") ->
                "身份验证未通过，请到「设置」里用 4 位配对码重新配对一次。"
            low.contains("aeadbadtag") || low.contains("invalidtag") ||
                low.contains("406") || low.contains("415") ||
                low.contains("x-vd-") || low.contains("encryption") ||
                low.contains("密钥") && low.contains("失败") ->
                "加密密钥校验未通过，请到「设置」里用 4 位配对码重新配对。"
            low.contains("403") ->
                "请求被中转网关或防火墙临时拦截，内容已保留在本地并会在联网同步时自动补传（如反复出现请把 /api/v1/ 加入反代或 WAF 白名单）。"

            // Network connectivity & timeouts
            low.contains("unable to resolve host") || low.contains("unknownhost") ->
                "找不到服务器地址，请检查手机网络是否正常，或核对设置里的后端地址。"
            low.contains("failed to connect") || low.contains("connectexception") ||
                low.contains("connection refused") || low.contains("econnrefused") ||
                low.contains("network is unreachable") ->
                "连不上电脑上的声记服务，请确认手机和电脑在同一网络，且电脑端的声记服务正在运行。"
            low.contains("timeout") || low.contains("timed out") ->
                "连接超时了，当前网络可能比较慢，请稍后再试。"
            low.contains("ssl") || low.contains("certpath") || low.contains("handshake") ->
                "安全证书校验失败，请检查服务器 HTTPS 地址或手机系统时间。"

            // Server & payload limits
            low.contains("413") || low.contains("too large") ->
                "这条内容体积过大，超出了服务器单次接收上限。"
            low.contains("500") || low.contains("502") || low.contains("503") || low.contains("504") ->
                "声记服务器暂时出了点小问题，请稍后重试（或检查电脑端服务状态）。"

            // MediaPlayer playback errors
            low.contains("mediaplayer") || low.contains("what=") ->
                "音频暂时无法播放，可能是文件尚未下载完整，请下拉刷新后再试。"

            // Captioner / AI key issues
            low.contains("pending_key") || low.contains("百炼") ->
                "电脑端还未配置语音识别 Key，录音已安全加密保存，配置后会自动补转写。"
            low.contains("caption") || low.contains("transcri") || low.contains("dashscope") ->
                "语音转写服务暂时不可用，录音已保留，稍后点「重试」即可重新识别。"

            // GitHub update check
            low.contains("github") && low.contains("404") ->
                "GitHub 仓库目前还没有已发布的安装包版本。"
            low.contains("github") || low.contains("检查更新失败") ->
                "暂时连不上 GitHub 检查更新，请检查网络或点击「GitHub 发布页」查看。"

            else -> {
                val cleaned = stripTechPrefix(raw ?: combined)
                if (cleaned.isNotBlank() && cleaned.any { it.code > 127 }) {
                    // Already readable Chinese message after stripping Java exception class prefix
                    cleaned
                } else {
                    "操作遇到一点问题，请稍后重试（详细技术日志可在「设置 → 临时调试日志」查看）。"
                }
            }
        }
    }

    private fun stripTechPrefix(text: String): String {
        return text
            .replace(Regex("^(?:[a-zA-Z0-9_.]+(?:Exception|Error|Throwable)\\s*:\\s*)+"), "")
            .replace(Regex("\\s*\\(HTTP\\s*\\d{3}\\)\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*\\(\\d{3}\\)\\s*$"), "")
            .trim()
    }
}
