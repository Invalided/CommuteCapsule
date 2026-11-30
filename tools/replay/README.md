# Offline replay

Feeds recorded traces into the pure decision logic in
`app/src/main/java/com/busnotice/commute/engine` and writes the decisions made
for each day as JSON. The engine currently covers metro station entry, train
boarding, arrival prediction from the eNB sequence, alighting, and the transfer
alert. Surface-leg boarding is taken from the recorded trace (open loop).

Build and run:

    JSON_JAR=/path/json.jar KOTLINC=/path/kotlinc tools/replay/build.sh
    java -cp build/replay/replay.jar:/path/json.jar:/path/kotlin-stdlib.jar \
        ReplayKt <trace-dir> <trips.json> <out.json>

`trips.json` describes each trip (trace key, active hours, legs with boarding
and alighting coordinates, default ride minutes, underground tracking areas).
It is local configuration and is not committed.

Known differences from the on-device service: the next train is estimated as
four minutes after station entry, transit card taps and partial-route joins
are not modelled, and step-count based alighting is not available for
historical traces.

Scores are produced by `tools/replay_eval`.

## HMM 模式

追加参数 `hmm` 时，地铁段启用沿线隐马尔可夫跟踪（`engine/MetroHmm.kt`）：

- 沿线模型 `MetroLine` 仅由当天之前的乘车记录学习：按到终点剩余时间排列地下基站，至少需要 3 趟且终点稳定。
- 隐藏状态为列车所在沿线位置，观测为服务基站；相邻位置允许切换误差，无观测时按典型行驶时间推进。
- 影响的判断：到站时刻预测、换乘提醒提前量（150 秒）、「基站长时间不变即下车」的否决、到达终点位置后的下车判定。
- 不带 `hmm` 参数时输出与规则版完全一致，可用于对照。

```
java -cp build/replay/replay.jar:json.jar:kotlin-stdlib.jar ReplayKt <轨迹目录> <行程配置.json> out_hmm.json hmm
```

## 卡尔曼模式

追加 `kf`（可与 `hmm` 组合为 `hmm,kf`）时，地面段换乘提醒启用一维卡尔曼滤波（`engine/KalmanTrack.kt`）：

- 状态为到换乘点的直线距离与接近速度；以 GPS 为主，忽略最近 60 秒内有 GPS 时的网络定位，偏差超过 3σ 的观测丢弃。
- 剩余时间由「距离 → 剩余时间」经验曲线 `DistProfile` 给出（仅由当天之前的 GPS 记录学习，至少 3 天）；不足时按限幅后的速度估算。
- 估计剩余时间不超过 150 秒即发出换乘提醒；最后一次采纳的定位超过 3 分钟则不使用滤波结果。
- 不带 `kf` 时输出不变。

