package com.busnotice.commute.engine

/** 检测阈值集中定义处。 */
object Tuning {
    object StartGuard {
        /** 误启动判定：判为「在家或公司」所需的定位精度上限（米）、停留时长（毫秒）与否决收起的步数增量 */
        const val PLACE_MAX_ACC_M = 50f
        const val DWELL_MS = 3 * 60_000L
        const val STEP_VETO = 30L
    }
}
