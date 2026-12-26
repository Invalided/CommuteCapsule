package com.busnotice.commute.engine

/**
 * 围栏启动的误启动判定（「仍在家或公司，未出发」）。纯逻辑，在线服务与单元测试共用。
 *
 * - 只采用行程开始之后的新定位：系统缓存的旧定位（定位自身时刻早于开始时刻）不参与，停留计时自行程开始起算；
 * - 判为「在家或公司」只认精度不超过 [Tuning.StartGuard.PLACE_MAX_ACC_M] 米的定位；同等精度的定位不在该处时停留计时清零，
 *   精度不足的定位不改变计时；
 * - 存在已出发的证据时不收起，并自此刻重新计时：当前连着上车站基站或处于地下区号，或停留期间步数增加
 *   [Tuning.StartGuard.STEP_VETO] 步以上。
 */
class StartGuard(private val startedAt: Long) {
    private var since = 0L
    private var stepBase = -1L

    /**
     * 一个定位：[time] 为定位自身时刻，[atPlace] 为该定位被判为家或公司，[steps] 为当前累计步数（未知为负），
     * [departEvidence] 为当前基站显示已在车站（上车站基站或地下区号）。停留满 [Tuning.StartGuard.DWELL_MS] 时返回 true。
     */
    fun onFix(time: Long, acc: Float, atPlace: Boolean, steps: Long, departEvidence: Boolean): Boolean {
        if (time < startedAt || acc > Tuning.StartGuard.PLACE_MAX_ACC_M) return false
        if (!atPlace) { since = 0L; return false }
        val walked = steps >= 0 && stepBase >= 0 && steps - stepBase >= Tuning.StartGuard.STEP_VETO
        if (since == 0L || departEvidence || walked) { since = time; stepBase = steps; return false }
        return time - since >= Tuning.StartGuard.DWELL_MS
    }
}
