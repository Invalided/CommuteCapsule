package com.busnotice.commute

/** 从系统 ANR 线程转储中提取主线程调用栈（纯逻辑，可单元测试）：只含类名与方法名，不含任何用户数据 */
object AnrTrace {
    const val MAX_LINES = 40
    private const val MAX_SCAN = 20_000

    fun mainStack(lines: Sequence<String>): List<String> {
        val out = ArrayList<String>()
        var inMain = false
        for ((i, raw) in lines.withIndex()) {
            if (i >= MAX_SCAN) break
            val l = raw.trimEnd()
            if (!inMain) {
                if (l.startsWith("\"main\"")) { inMain = true; out += l.take(160) }
                continue
            }
            if (l.isEmpty()) break
            val t = l.trim()
            if (t.startsWith("at ") || t.startsWith("- ") || t.startsWith("native:") || t.startsWith("| state=") || t.startsWith("| held")) out += t.take(160)
            if (out.size >= MAX_LINES) break
        }
        return out
    }
}
