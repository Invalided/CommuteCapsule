package com.busnotice.commute

import android.app.Application

class CapsuleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Transit.init(this)
        // 加载本机加密密钥，把旧版本的明文原始定位与行程记录转为密文，并把此前日期的行程记录整理为压缩块
        Thread({
            runCatching { LocalCrypto.warm(this) }
            // 上一趟行程记录未正常收尾（进程被系统终止）：补写可重算的收尾事件；仍会被恢复的行程除外
            runCatching { TripFinalize.runPending(this) { f -> f.name == CommuteService.resumableTraceName(this) } }
            runCatching { TraceStore.migrateAll(this) }
            runCatching { Places.encryptStoredSamples(this) }
            runCatching { TraceStore.compactAll(this) }
            runCatching { TraceStore.refreshLocked(this) }
            runCatching { MigrationStore.expireUndo(this) }
            runCatching { RouteLink.backfillOnce(this) }
        }, "local-crypto").start()
    }
}
