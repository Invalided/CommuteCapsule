package com.busnotice.commute

/**
 * 行程相关本地存储的键与文件名的唯一来源。写入与读取必须经由同一函数生成键，
 * 以保证任何已保存的数据都能以相同的键读回。
 */
object TripKeys {
    /** 行程标识前缀长度 */
    const val TRIP_PREFIX_LEN = 8

    /** 行程标识前缀：行程记录文件名、地铁基站存档键、复盘记录均使用此前缀 */
    fun trip8(tripId: String): String = tripId.take(TRIP_PREFIX_LEN)

    /** 某一段的存储键（地铁基站存档、各类按段缓存）：「行程前缀:段序号」 */
    fun legKey(tripId: String, leg: Int): String = trip8(tripId) + ":" + leg

    /** 由段存储键取回行程前缀 */
    fun trip8OfKey(key: String): String = key.substringBefore(':')

    /** 由段存储键取回段序号；格式不符时为 null */
    fun legOfKey(key: String): Int? = key.substringAfter(':', "").toIntOrNull()

    /** 某一行程的行程记录文件名后缀 */
    fun traceSuffix(tripId: String): String = traceSuffixOf8(trip8(tripId))

    /** 由行程前缀得到行程记录文件名后缀 */
    fun traceSuffixOf8(trip8: String): String = "_$trip8.jsonl"

    /** 某一天某一行程的行程记录文件名；[day] 为 ISO 日期（yyyy-MM-dd） */
    fun traceFileName(day: String, tripId: String): String = day + traceSuffix(tripId)
}
