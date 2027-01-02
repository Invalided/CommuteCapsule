package com.busnotice.commute.engine

/** 检测阈值集中定义处。 */
object Tuning {
    object StartGuard {
        /** 误启动判定：判为「在家或公司」所需的定位精度上限（米）、停留时长（毫秒）与否决收起的步数增量 */
        const val PLACE_MAX_ACC_M = 50f
        const val DWELL_MS = 3 * 60_000L
        const val STEP_VETO = 30L
    }

    object MetroLearn {
        /**
         * 行程开始前的基站判断（已上车、列车开出后才执行判断的情况）：除上车站基站外，另接受驶离模型中紧随上车站的至多
         * [START_LINE_CELLS] 个沿线基站，且其剩余时间不少于上车站剩余时间减 [START_LINE_WINDOW_MS]（约开出后 5 分钟内）
         */
        const val START_LINE_CELLS = 3
        const val START_LINE_WINDOW_MS = 300_000L
    }
}
