<div align="center">

<img src="docs/images/icon.svg" width="80" height="80" alt="通勤胶囊图标">

# 通勤胶囊 CommuteCapsule

**本地优先的 Android 通勤陪伴应用**

<p align="center">
  <a href="https://github.com/Invalided/CommuteCapsule/releases"><img src="https://img.shields.io/github/v/release/Invalided/CommuteCapsule?include_prereleases&label=version&color=E8C27A" alt="version"></a>
  <img src="https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white" alt="Android 12+">
  <img src="https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin 2.1">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0-2E7D32" alt="license AGPL-3.0"></a>
</p>

</div>

一个本地优先的 Android 通勤陪伴 App：自动识别出门时间、所乘的公交或地铁段以及剩余站数，在系统的实时通知胶囊中全程提醒，到站前提示下车。所有学习都在手机本地完成，App 不上传任何行程数据；原始定位和行程轨迹在本机加密存储，密钥保存在系统密钥库中，不随备份迁移。开启系统备份时，行程和学习结果可随手机备份与换机迁移，原始定位记录不备份（见 [PRIVACY.md](PRIVACY.md)）。

> 本仓库只包含引擎、界面和通用数据接口，**不包含任何真实线路、站点或到站数据**。可使用内置的虚构「演示城市」体验完整流程；日常使用时，在「我的线路」中按乘车顺序填写站名即可建立线路，站点位置由本机行程记录逐步学习。

<p align="center"><img src="docs/images/cover.jpg" width="720" alt="通勤胶囊"></p>

## 演示视频

https://github.com/user-attachments/assets/ed941a36-0ca4-4f84-857b-b4fdbf0b71c9

<p align="center"><sub>时长 2 分 14 秒，含音频（默认静音），线路与站点均为虚构。</sub></p>

## 实机截图

<table>
  <tr>
    <td align="center" width="33%"><img src="docs/images/screenshot-1-depart.jpg" width="240" alt="出发前：步行与进站倒计时"><br><sub>出发前：步行与进站倒计时</sub></td>
    <td align="center" width="33%"><img src="docs/images/screenshot-2-station.jpg" width="240" alt="已进站：本趟与下趟时间"><br><sub>已进站：本趟与下趟时间</sub></td>
    <td align="center" width="33%"><img src="docs/images/screenshot-3-capsule.jpg" width="240" alt="熄屏状态栏胶囊"><br><sub>熄屏状态栏胶囊</sub></td>
  </tr>
  <tr>
    <td align="center" width="33%"><img src="docs/images/screenshot-4-riding.jpg" width="240" alt="乘车中：剩余站数与下车时间"><br><sub>乘车中：剩余站数与下车时间</sub></td>
    <td align="center" width="33%"><img src="docs/images/screenshot-5-alight.jpg" width="240" alt="准备下车提醒"><br><sub>准备下车提醒</sub></td>
    <td align="center" width="33%"><img src="docs/images/screenshot-6-arrived.jpg" width="240" alt="到达：全程用时"><br><sub>到达：全程用时</sub></td>
  </tr>
</table>

<sub>以上截图均为演示模式实机录屏，线路与站点均为虚构。</sub>

## 能做什么

- **多段行程**：公交 / 地铁 / 自定义班车混合换乘，每段可设多个候选，哪个先来坐哪个
- **自动开始与结束**：按时间窗 + 离开常去地点自动弹出，到家 / 到公司自动收起；用户设的时间窗程序绝不自动修改
- **地下也能追踪**：坐地铁时没有 GPS，用手机连接的基站区号（TAC / eNB）学习「在地下的第几段」，推算还剩几站
- **三级降级**：实时到站 → 本机学到的时刻表 → 按站距和间隔的先验估算；没有实时数据也能用
- **省电与保活**：精确闹钟分段唤醒、熄屏冻结检测、被杀后恢复且不重复提醒
- **回放**：行程记录可导出，用于离线回放和回归测试；内置演示回放（虚构数据）
- **我的线路**：按乘车顺序填写站名即可建立线路，无需坐标；支持线路文件导入导出，新建行程时可搜索线路名或站名直接选用（见「首次使用」）
- **换机迁移**：在设置中导出加密的迁移文件，在新手机上用恢复码（文字或二维码）导入；可选包含行程轨迹和原始定位，导入后可撤销一次

## 首次使用

1. **安装**：从 [Releases](../../releases) 下载 APK 安装。从旧版本升级时直接覆盖安装，数据保留。
2. **授予权限**：按引导开启精确定位、后台定位（始终允许）、通知与实时通知、电池优化（不优化）等，各权限用途见 [PRIVACY.md](PRIVACY.md)。首页「设置检查」列出尚未开启的项目。
3. **准备线路**：建议先在「设置 → 线路数据 → 我的线路」中建立常坐的线路（可同时生成反向线路），也可导入线路文件。
4. **新建行程**：依次添加各段公交、地铁或班车，搜索线路名或站名即可从「我的线路」中选用；然后设置出门时间窗。时间窗只由用户修改，App 学到的规律仅以建议形式显示。

<table>
  <tr>
    <td align="center" width="33%"><img src="docs/images/routes-1-editor.jpg" width="240" alt="新建线路：粘贴站名列表"><br><sub>新建线路：粘贴站名列表</sub></td>
    <td align="center" width="33%"><img src="docs/images/routes-2-list.jpg" width="240" alt="我的线路：去程与返程"><br><sub>我的线路：去程与返程</sub></td>
    <td align="center" width="33%"><img src="docs/images/routes-3-search.jpg" width="240" alt="添加公交：搜索结果按来源分组"><br><sub>添加公交：搜索结果按来源分组</sub></td>
  </tr>
</table>

5. **家和公司**：可不设置，App 将在约 3 天内自动识别；也可在「设置 → 家和公司」中立即设置。
6. **首次乘车**：在出门时间窗内离开出发地后，App 自动开始行程并在通知中显示进度。按车速自动判断上车后 2 分钟内，通知中提供「未上车」按钮，用于撤回误判。站点位置与时刻随乘车次数增加而逐步准确。
7. **换机迁移**：在「设置 → 迁移到新手机」中导出加密的迁移文件与恢复码，在新手机上通过「从迁移文件恢复」导入。

## 数据来源

本仓库不包含任何真实线路、站点或到站数据，App 通过以下方式获取线路信息：

- **我的线路**：按乘车顺序填写站名，无需坐标，适用于任何城市，站点位置在乘车过程中学习。
- **演示数据**：内置虚构的「演示城市」，用于熟悉完整流程。
- **边用边学**：不使用数据源，新建行程时直接记下线路名和站名。

到站时间按三级降级取得：实时到站数据（仅在接入的数据源提供时可用）→ 本机学到的时刻 → 按站距和发车间隔估算。未接入实时数据时，App 依靠后两级工作。

## 架构

![架构图](docs/images/architecture.png)

- `Transit.kt`：数据接口层。定义线路、站点、来车信息的统一格式，以及数据源要实现的两个接口（`StaticSource` / `RealtimeSource`）。引擎只认这层，换数据源不用改引擎；坐标统一 WGS-84
- `MockSource.kt`：内置虚构数据源，也是实现新数据源的参考
- `StopSearch.kt`：线路 / 站点选择器的搜索来源接口（`StopSearchSource`），可注册多个来源并合并结果；查不到时可直接记下线路名和站名
- 纯决策逻辑都在普通 Kotlin 类里，有 JVM 单元测试（`gradle testDebugUnitTest`）

## 替换内置数据源（开发者）

用于替换内置的演示数据，需要重新编译 App；日常使用建议直接使用「我的线路」，无需编译。

最快的方式是使用模板：

```bash
cp -r examples/json-source app/src/extra   # 复制模板
# 编辑 app/src/extra/assets/transit.json，填写线路和站点
```

然后推送或本地编译即可。`app/src/extra` 存在时会自动编入 App，可在菜单「数据源」中查看。详见 [examples/json-source](examples/json-source)。

如需接入实时来车或其他数据，实现 `StaticSource` / `RealtimeSource` 两个接口，见 [docs/DATA_SOURCE.md](docs/DATA_SOURCE.md)。数据的来源及其使用许可由使用者自行负责；本仓库不提供、不推荐任何具体数据源。

## 权限与隐私

每个权限的用途见 [PRIVACY.md](PRIVACY.md)。所有记录保存在本机，仅在用户主动导出时才会离开手机；迁移文件以恢复码派生的密钥加密，恢复码不写入文件。

## 构建

推送到 GitHub 后 Actions 自动编译 release APK 并运行单元测试与 lint；打 `v主.次.修订` 标签时发布正式版到 Releases，打 `v主.次.修订-后缀` 标签（如 `v0.5.0-beta.2`）时发布测试版（GitHub 预发布版本），说明取自 [CHANGELOG.md](CHANGELOG.md)，R8 映射文件 `mapping.txt` 一并附上。App 默认只检查正式版更新，在「设置 → 更新」中开启「接收测试版更新」后也会收到测试版。默认包名为 `io.github.commutecapsule`，可通过环境变量 `APP_ID` 修改。需要固定签名时，在仓库 Secrets 里配置 `SIGNING_KEYSTORE_B64`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`，debug 与 release 构建均使用该签名；不配置则使用 Android 默认调试签名。

要求 Android 12+（`minSdk 31`），实时通知胶囊需要 Android 16。

## 许可

[AGPL-3.0](LICENSE)。使用的第三方库（AndroidX、Kotlin 协程、ZXing core）均为 Apache-2.0 许可。

## 社区

欢迎在 [LINUX DO](https://linux.do) 社区交流与反馈。
