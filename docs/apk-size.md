# CampusFlow Android 安装包审计

2026-12-15，main 分支 825a65d，AGP 9.2.1，JDK 21。使用同一工作区与 SDK。1 MB = 1,000,000 字节，APK 用实际文件长度，分类用 ZIP 压缩后条目长度。Debug 对比通用签名包，Release 对比未签名包。单架构此前不存在，节省量按原通用包计算。

|指标|优化前 MB|优化后 MB|减少 MB|降幅|
|---|---:|---:|---:|---:|
|Debug 通用|83.4973|50.1029|33.3944|39.99%|
|Release 通用|78.7921|36.3601|42.4320|53.85%|
|ARM64 Release|无，参照 78.7921|24.9317|53.8604|68.36%|
|ARM32 Release|无，参照 78.7921|22.4372|56.3550|71.52%|
|通用原生库|60.4059|25.3404|35.0655|58.05%|
|通用 DEX|9.3366|2.3880|6.9486|74.42%|
|通用 Assets|8.3704|8.3685|0.0019|0.02%|
|通用资源表及 res|0.5373|0.1782|0.3591|66.84%|

## 分阶段实测

|Release 阶段|ARM64 MB|ARM32 MB|通用 MB|
|---|---:|---:|---:|
|仅拆包|54.3354|42.7601|78.7921|
|再压缩 JNI|32.2456|29.7510|43.6740|
|再启用 R8、资源精简和高德规则|24.9317|22.4372|36.3601|

ARM64 按实施顺序分别节省 24.46、22.09、7.31 MB。通用包主要收益来自 JNI 压缩。ZIP 解压后条目总和原为 96.2166 MB，现为通用 74.5191、ARM64 50.0914、ARM32 38.5207 MB。Debug ARM64 37.9093、ARM32 34.9273 MB。

## 依赖、资源与构建

- dependencies 图仅有一套高德合包。Compose 预览用于 AuthScreen，工具和测试依赖按构建类型隔离。HTTP 与 JSON 使用平台 API。未发现需要额外保护的业务反射入口。启动图标已有 WebP 和矢量版本，无业务 assets、jniLibs、字体和 raw。Lint 未报告未用资源。无手工删除或替换，未计入额外收益。
- 通用包没有重复路径，基准和新包均有 14 组相同 CRC 与长度的条目，保留独立资源路径。按架构核对原生库和 assets 的路径及 CRC，只有编译产生的 dexopt 基线配置发生变化。高德 JAR 仅含 ARM 双架构，无 consumer 规则。AndroidX 另带 x86、x86_64 图形库。
- 历史提交 3bb92d2 引入关闭优化的配置，未查明明确理由。直接启用新 DSL 需要 gradual 支持标志，故使用已验证的 minify、shrinkResources 和默认 optimize 配置。保留入口依据[高德开发注意事项](https://lbs.amap.com/api/android-sdk/guide/create-project/dev-attention)。组合包定位融合与 APS 请求代码引用缺失的 GnssSoftLocator 和 FastMath，依据 R8 missing_rules 仅豁免这两个类。规则不会补齐类，对应分支仍有运行风险。R8 另提示高德离线下载控件的四个固定 styleable 字段可能影响资源精简，当前业务未使用该控件。
- 三包 zipalign -c -P 16 4 通过，所有 so 为 Deflate。合并清单 com.campus，API 24–36，extractNativeLibs=true，MainActivity 与 APSService 均在。apksigner 确认三包均未签名。versionCode=1，versionName=1.0。正式升级需要原证书并核对版本和高德 SHA1。
- ARM64 全部 ELF LOAD 段至少 16 KB 对齐，ARM32 地图核心仅 4 KB。压缩不会改变 ELF，参见 [Android 页大小说明](https://developer.android.com/guide/practices/page-sizes)。模拟器实测 ARM64 提取三库共 35.98 MB，连同 APK 约 60.91 MB，未计运行数据和编译缓存。相同架构未压缩包可直接映射库，压缩会增加提取开销。

## 验证记录

clean、testDebugUnitTest、assembleDebug、assembleDebugAndroidTest、assembleRelease、lintRelease 均成功。单测 35/35，无失败或跳过。Lint 0 错误、9 警告，涉及目标 API、标签、依赖版本、KTX 和版本目录。分析工具自动发现、双包比较和超限退出已验证。

Pixel_10 API 37 只读模拟器，16 KB 页。原通用和优化 ARM64 Release 副本使用同一调试证书，覆盖安装成功，优化后登录页可见。am start -S -W 三次冷启动分别为 2264/2347/2266 ms 和 2511/1918/1335 ms。原包使用 x86_64，后者为 ARM64 转译，构建负载不同，无法单独归因于压缩。正式签名、ARM32、API 24 真机、正式账号登录和会话、推荐列表、刷新、评价、管理端版本冲突、深色模式与正式 Release 地图全链路尚未验收。

## 进一步选择

保留现有 3D 方案已达目标。[轻量版](https://lbs.amap.com/api/lightweight-android-sdk/download)有单独 SDK，需要重验搜索、定位、渲染与生命周期。2D 有历史混淆说明，未确认同版本持续支持或可直接替代。静态图失去拖动选点，WebView 增加网络和桥接开销。AAB 可按设备分发，已拆分的 ARM64 相比通用包少 11.43 MB，商店实际下载量需另测。

## 文件位置

- app/build/outputs/apk/release/ 下的 app-arm64-v8a-release-unsigned.apk、app-armeabi-v7a-release-unsigned.apk、app-universal-release-unsigned.apk。
- app/build/outputs/mapping/release/mapping.txt、app/build/reports/tests/testDebugUnitTest/index.html、app/build/reports/lint-results-release.html。
- 本机 build/audit/ 下的 base.log、split.log、zip.log、protected.log、clean.log、final.log、apks.txt、device.txt 和 mapping.txt。基准文件为 app-debug.apk 与 app-release-unsigned.apk。构建输出均不提交。

## 模拟器补充结果与历史目录

ARM64 Debug 在同一模拟器运行 AuthFlowTest 与 OriginPickerTest，启用 verifyMapLocation，6/6 通过（51.364 秒）。覆盖认证界面、地图渲染、模拟定位、点击确认和真实地址搜索。不能替代混淆后正式签名地图验收。

执行 clean 前，历史 app/build/validation 的移动失败，复制未完成，清理仍继续执行。原先统计 1,069 个文件，从备份恢复 834 个，另从根目录 UML ZIP 补回 33 个图与源文件，尚差 202 个。原有 node_modules 目录链接也未恢复。请勿将历史资料长期存放在 Gradle 构建目录中。
