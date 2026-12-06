# Geo Mock

*[English](README.md)*

一个 Android 应用：从自己网络里的 NMEA 数据源取坐标，作为模拟 GPS 定位交给系统，手机上所有应用看到的都是这个位置。

Kotlin + Jetpack Compose（Material 3，动态取色），UI 和网络都没有引第三方库。每次 push 由 CI 构建：单元测试、Android lint、release APK。

模拟出来的定位保留系统的 `isMock` 标记。这里没有任何隐藏模拟痕迹的东西，也没有任何针对其他应用反作弊或风控的设计。

---

## 界面截图

| | |
|---|---|
| <img src="docs/screenshots/app-running.jpg" width="240"><br>运行中：实时坐标、运行时长、服务器通告的地点列表 | <img src="docs/screenshots/stats-and-test-run.jpg" width="240"><br>多地点的有限测试任务，以及频率、TCP 建连耗时、重连计数 |
| <img src="docs/screenshots/notification.jpg" width="240"><br>前台服务通知：阶段、服务器地址、打开 / 停止 | <img src="docs/screenshots/retrying.jpg" width="240"><br>一次真实失败按原样呈现：`ECONNREFUSED`，以及下次重试前的退避 |
| <img src="docs/screenshots/google-maps.jpg" width="240"><br>Google 地图解析到模拟位置 | <img src="docs/screenshots/google-earth.jpg" width="240"><br>Google 地球，同一个定位 |
| <img src="docs/screenshots/developer-options.jpg" width="240"><br>开发者选项里把 Geo Mock 选为模拟位置应用 | <img src="docs/screenshots/quick-settings.jpg" width="240"><br>服务运行中的快捷设置面板 |

截图取自维护者手机上的 0.2.x–0.3.x，所以版本号比当前发布版旧；0.4.0 没有改动这些界面，只是未配置的安装现在会显示
`NOT CONFIGURED`。唯一的修改是把 Wi-Fi 名称打码（两张）。图中的 `10.0.0.x` 是私有网段的局域网地址。

---

## 为什么会有这个项目

我的本职是 IT 基础设施运维——服务器、网络、防火墙、监控。做这个之前我没写过 Kotlin，对 Android 权限模型的理解停留在"用户点同意"。

我需要让一台 Android 手机的定位跟着一个外部数据源走：数据源通过 TCP 吐 NMEA 语句（`$GPGGA,...`，就是 GPS 模块那种文本格式），手机接收、解析、设置成系统定位。

这事有现成方案，应用商店里的 NTRIP 客户端本来就干这个。装上，填地址端口，连接。

超时。

接下来四十分钟我都当成网络问题在查：端口、防火墙、换地址、换网络环境，又怀疑手机上某个代理类应用影响了路由。最后在路由器上抓包，看到一个让我重新理解问题的结果：**零个 SYN 包。** 连接请求根本没有离开手机。

转头上 ADB，两条命令，大约一分钟定位：

```
adb shell dumpsys package <包名> | grep targetSdk
adb shell appops get <包名>
```

手机是 Android 17（API 37）。那个 app 的 targetSdk 也是 37，而它的清单里没有声明 `ACCESS_LOCAL_NETWORK`。

按[官方的本地网络权限文档](https://developer.android.com/privacy-and-security/local-network-permission)：本地网络保护从 Android 17（API 37）开始强制，**只对 targetSdk 达到 Android 17 及以上的应用生效**，这类应用默认被阻断访问本地网络；文档写明的现象是 **TCP 连接通常表现为 timeout**（UDP 是 `EPERM`）。没有报错文案，没有权限弹窗。而 `appops set`、`pm grant` 对一个清单里根本没声明的权限是空操作——所以从外部看，这个 app 在这台手机上就是用不了，除非作者发一版把权限声明上。

> 需要说清楚的两点，别传成都市传说：一是这条限制的适用条件是**应用的 targetSdk**，不是"Android 17 的手机一律拦"；二是"静默超时"是官方文档写的 TCP 典型表现，不是我的猜测，但它只发生在"该管且没授权"的情况下。Android 16 时期那套 `RESTRICT_LOCAL_NETWORK` / `NEARBY_WIFI_DEVICES` 的 opt-in 配置，官方已标记为废弃。

由此只剩一个需要判断力的决定：限制只针对 targetSdk ≥ 37 的应用，那么 targetSdk 压在 35 的应用就不在范围内。这个决定之后的事情都是实现问题。

**真正付了学费的是前面那四十分钟。** 手机是嫌疑对象的时候，第一步就该去问手机本身，而不是在外围猜。

## 三个值得记下来的坑

**1. 模拟定位不是一个开关，是三个。** 第一个能跑的版本接管了 `gps` test provider，`adb shell dumpsys location` 里坐标确实变了——但地图上位置在目标点和我的真实位置之间反复横跳。现代 Android 的定位至少来自三条互相独立的路：`LocationManager` 的 `gps` provider、它的 `network` provider（基站和 Wi-Fi）、以及 Google Play services 的融合定位（FLP），绝大多数应用实际用的是最后这个。只堵一条，另外两条照常上报真实位置。三条都接管之后跳变消失——紧接着撞上第二层：FLP 的 mock 接口抛 `SecurityException`，因为**调用方自己必须持有 `ACCESS_FINE_LOCATION`**：要发布一个假位置，先得有资格读一个真位置。

**2. 让它活下来，比让它能用难得多。** 功能齐了之后的大部分版本都在处理同一个问题——它怎么在一台每天在用的手机上持续活着。`specialUse` 前台服务，避免进程被杀；快捷设置磁贴，不用打开应用；开机广播接收，重启或应用更新不至于悄悄没了；引导申请电池优化豁免，否则 OEM ROM 会掐掉 socket；被系统或厂商拦住联网时给一条**能照着做**的提示，而不是干巴巴一句"连接失败"；指数退避重连；以及陈旧数据保护——超过 N 秒没有新定位就主动摘掉 test provider，宁可退回真实定位，也不让系统一直用一个冻住的坐标。

**3. 连接成功不等于链路可用。** 0.3.1 加了备用地址，实测发现根本不切换。原因是：TCP 连接成功了，但一个字节都没收到。手机上的 VPN / 隧道类应用自己把三次握手完成了，然后在转发阶段失败、把连接 reset 掉。`connect()` 返回成功，重连逻辑就没有触发条件，应用一直等。0.3.3 的修法是把"连上了但没收到任何一行数据"也算作失败，照样切下一个地址。做运维的天天在处理这类事（端口通了不代表服务正常），但在应用代码里第一次遇到。

## 这里有哪些是可验证的

这个仓库是一份**脱敏快照**。原始的提交历史和它的构建产物留在私有侧，因为早期提交和每一个归档 APK 里都带着我自己节点的地址。所以上面这些叙述是**陈述，不是你能在这个仓库里审计的东西**——把这点讲明，谁都不必为它多信我一分。

能在这里审计的是：

- **这个仓库自己的 CI 记录。** 第三方平台上的日志，不是我自己写的。每次构建都用 `apksigner` 打印签名证书和 APK 的 SHA-256。
  GitHub 只对已登录账号开放日志内容，所以这两个值在 [v0.4.0 的 Release
  说明](https://github.com/parkerzhang-claude/geo-mock/releases/tag/v0.4.0)里逐字重复了一遍，不登录也能看。
- **Release 里的 APK。** 自己重算，逐个值和那份日志比对：
  ```
  sha256sum geo-mock-0.4.0.apk
  apksigner verify --print-certs geo-mock-0.4.0.apk
  ```
  对不上，说明这个包不是那次构建出来的。（CI 产物默认只留 90 天，Release 附件不会过期，所以 APK 放在 Release 里。）
- **源码和一个演示数据源。** clone 下来，跑 `demo/nmea_demo_server.py`，在你自己的设备上把上面描述的行为复现一遍。

## 它怎么工作

```
NMEA TCP 数据源（GGA/RMC，1 Hz）              Android 手机
  例如局域网里 10.0.0.20:3001            ->   Geo Mock 前台服务
                                                |- LocationManager "gps"     test provider
                                                |- LocationManager "network" test provider
                                                `- Play services 融合定位，mock 模式
```

- **解析** (`NmeaParser.kt`)：最小 NMEA 0183 实现。只处理 `GGA` 和 `RMC`，校验 checksum，任何不是有效定位的输入都返回 `null`；`GGA` quality 为 `0`、`RMC` status 为 `V` 都拒掉。
- **服务** (`MockSyncService.kt`)：`specialUse` 前台服务持有 TCP 连接，逐行解析并推给上面三条 provider。通知栏显示当前阶段和服务器地址，带「打开」「停止」两个操作。
- **两个地址**：主地址 + 可选备用地址，按顺序尝试，并应用上面那条"连上了但不发数据"的判定。一次收到过数据的会话结束后，下次仍从主地址开始。
- **重连退避** 2-4-8-15-30 秒。**陈旧保护**：N 秒（5/10/30 可选）没有有效定位就摘掉 test provider。
- **provider 自动恢复**：如果别的东西摘掉了我们的 test provider（另一个模拟定位应用、用户重新选择了模拟位置应用），`setTestProviderLocation` 会抛 `IllegalArgumentException`；服务重新注册一次并重试，并在界面上计数。
- **快捷设置磁贴** 一键开关。Android 拒绝后台启动前台服务时，磁贴改走一个不可见的中转 Activity。
- **重启或应用更新后恢复**，但只在用户此前是运行状态时。
- **省电**：默认只记录错误（详细日志是设置里的开关）；通知和磁贴只在阶段变化时刷新，不是每条定位都刷。

### 不内置任何地址

全新安装没有服务器地址。所有入口——应用、磁贴、中转 Activity、开机恢复——都会停在 `NOT CONFIGURED` 状态：不连接、不重试，直到保存了地址。从 0.3.3 及更早版本升级上来时，会丢弃那一版内置的默认地址（因为那不是任何人选的），你自己保存过的地址保留。

## 试一下

仓库里带了一个演示数据源：`demo/nmea_demo_server.py`，只用标准库。它以 1 Hz 发 `GGA` + `RMC`，并通告三个地点（默认是樟宜机场基准点 1.35921, 103.98933，取自新加坡 AIP AD 2 WSSS 资料）。放在手机能访问到的任何地方跑——笔记本，或者装了 `python3` 的路由器：

```
python3 demo/nmea_demo_server.py --host 0.0.0.0 --port 3001
```

装上应用，授权，把地址指过去：

```
adb install -r geo-mock-0.4.0.apk
adb shell appops set io.geosync.mock android:mock_location allow
adb shell pm grant io.geosync.mock android.permission.POST_NOTIFICATIONS
adb shell pm grant io.geosync.mock android.permission.ACCESS_FINE_LOCATION
adb shell am start -n io.geosync.mock/.MainActivity
```

在**设置**里填地址和端口，然后点那个大开关。开发者选项里的「选择模拟位置信息应用」必须选成 Geo Mock——应用内的**权限诊断**卡片会检查这一项，以及定位权限、通知权限、电池不受限制，每项都有一个直接跳到对应设置页的按钮。确认系统真的采纳了这个位置：

```
adb shell dumpsys location | grep -A3 "gps provider \[mock\]"
```

运行中可以切换地点；也可以跑一个有限的测试任务，按顺序走若干个点、设置每点停留时间和轮数，并把 CSV 写到 `Download/GeoMock/`。

### 回滚

在应用里（或磁贴上）停止，`adb uninstall io.geosync.mock`，然后开发者选项 →「选择模拟位置信息应用」→ 无。

## 构建

GitHub Actions，`.github/workflows/build.yml`：`testReleaseUnitTest lintRelease assembleRelease`。仓库里没有 Gradle wrapper，CI 固定 Gradle 8.11.1 + JDK 17。产物：`geo-mock-release-apk`，以及 lint 生成了报告时的 `lint-report`。

除了"能编译"，工作流还检查三件事，这三件和功能没关系，纯粹是运维习惯带过来的：

- **lint 必须过**（`lintRelease`），不只是编译器过。
- **versionCode 不允许变小**，`versionName` 变了就必须给新的 `versionCode`——否则 APK 会悄无声息地不再能原位升级。和父提交比。
- **签名证书和 APK 的 SHA-256** 每次构建都用 `apksigner` 打印到日志里，这样一个 APK 可以对应到产出它的那次提交。这条当时是随手加的，结果成了上面"可验证"那一节的全部依据。

release 构建用仓库 secrets 里的固定密钥签名（`GEO_KEYSTORE_B64` / `GEO_KEYSTORE_PASS`，PKCS#12 + base64），所以每次构建出来的包都能原位升级——这把密钥是用 `openssl` 生成的而不是 `keytool`，因为当时那台机器上没有 JDK。没有这两个 secret 的 clone 或 fork 仍然能构建和测试，只是 release APK 是未签名的，工作流日志里会写明。
在本仓库里这把密钥不是可选项：secret 缺失、或者 APK 过不了 `apksigner verify`，构建直接失败。
所以本仓库的绿灯意味着 APK 确实用发布密钥签过名。

R8/minify 是故意关掉的：反射加 Play services 需要写 keep 规则，而这个应用不在乎 APK 体积。

## Android 17 的本地网络访问

`targetSdk` 在 `app/build.gradle.kts` 里是 **35**，这是故意的；`ACCESS_LOCAL_NETWORK` 也是故意**不**声明的。这不是没人维护的遗留配置。

按[本地网络权限文档](https://developer.android.com/privacy-and-security/local-network-permission)：本地网络保护从 Android 17（API 37）开始强制，**只对 targetSdk 达到 Android 17 及以上的应用生效**；targetSdk 为 36 及以下的应用，通过 `INTERNET` 权限附带的隐式授权保留本地网络访问，并且文档明确要求在 targetSdk 达到 37 之前**不要**声明或申请 `ACCESS_LOCAL_NETWORK`。Android 16 时期的 opt-in 配置（`RESTRICT_LOCAL_NETWORK` / `NEARBY_WIFI_DEVICES`）已废弃。至于缺权限时的现象，同一页写的是 **TCP 连接通常表现为 timeout**，UDP 为 `EPERM`。

timeout 同时也是厂商网络限制在应用内部呈现出来的样子，所以 `connectError()` 把 `EPERM` / `EACCES` / `Permission denied` 转成一条指向逐应用联网开关的、能照着做的提示，而不是打印一个裸 errno。

把 `targetSdk` 提到 37 及以上，就意味着要声明 `ACCESS_LOCAL_NETWORK`、在运行时申请，并处理拒绝和撤销。

## 安全

NMEA 数据源是明文、无认证的。能访问到那个端口的人就能读到正在推送的位置；能访问到手机那一侧数据源的人就能给它喂一个位置。把端口留在局域网或私有隧道里，不要暴露到公网。

签名密钥从不进仓库，只存在仓库 secrets 和维护者本机。丢了的代价是一次卸载重装。

## 申请了哪些权限，以及为什么

| 权限 | 为什么 |
|---|---|
| `INTERNET` | 连接 NMEA 数据源的 TCP |
| `ACCESS_MOCK_LOCATION` | 模拟定位，通过开发者选项授予，不是运行时弹窗 |
| `ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION` | 没有它们，Play services 的 `setMockMode` / `setMockLocation` 抛 `SecurityException` |
| `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE` | socket 得在息屏后继续活着 |
| `POST_NOTIFICATIONS` | 前台服务通知 |
| `RECEIVE_BOOT_COMPLETED` | 重启后恢复，且仅在此前是运行状态时 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 否则 OEM ROM 会掐掉 socket 或开机启动 |

## 版本

| 版本 | 变更 |
|---|---|
| 0.4.0 | 不再内置服务器地址；未配置时所有入口都停在 `NOT CONFIGURED`；新增演示 NMEA 数据源 |
| 0.3.3 | 连上但一行数据都没发的主机算作失败，从而会切到备用地址 |
| 0.3.2 | 头部显示真实的 `BuildConfig.VERSION_NAME` |
| 0.3.1 | 可选的备用地址 |
| 0.3.0 | 服务器通告地点、地点选择器、带 CSV 日志的有限测试任务 |
| 0.2.3 | 重启/更新后恢复、电池豁免引导、联网被拦时给可操作提示 |
| 0.2.2 | 声明融合定位 mock 模式需要的定位权限 |
| 0.2.1 | 接管 network provider 和 Play services 融合定位 mock 模式，Google 系应用不再混入真实 Wi-Fi 定位 |
| 0.2.0 | Kotlin / Compose M3 重写，磁贴、退避重连、陈旧保护、DataStore |

## 适用范围

面向定位相关功能的开发与测试：地图应用调试、LBS 业务验证、GNSS 数据回放。Android 的模拟定位是系统提供的开发者功能，需要用户在开发者选项里手动指定模拟位置应用。本项目不针对、也不声称涉及任何应用的反作弊或风控检测。

## 许可

Apache License 2.0，见 [LICENSE](LICENSE)。
