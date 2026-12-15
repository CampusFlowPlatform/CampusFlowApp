# CampusFlow 校园学习空间项目说明书

**校内 AI 创作大赛版｜2026 年 12 月 12 日**

项目范围为 ESP32-S3 固件、Spring Boot 服务和 Android App。Vue Web 与 Android 共用业务服务。源码以第九章列出的本地版本为准，实验结论以第六章列出的验收记录为准。

## 目录

1. [项目总览](#chapter-1)
2. [通信协议与数据规范](#chapter-2)
3. [硬件与固件系统设计](#chapter-3)
4. [后端服务系统设计](#chapter-4)
5. [移动端 App 系统设计](#chapter-5)
6. [系统联调与量化测试报告](#chapter-6)
7. [部署与开发运维指南](#chapter-7)
8. [终端用户使用手册](#chapter-8)
9. [附录](#chapter-9)

<a id="chapter-1"></a>

## 第一章　项目总览

### 1.1 项目背景与目标

学生寻找自习地点时，需要同时判断空间是否开放、距离是否合适、现场是否拥挤以及是否适合安静学习。CampusFlow 将教室资料、现场人数、环境声音估算和公开评价汇总到同一查询入口，帮助学生在出发前选择空间。当前样机以湖南科技大学第一教学楼教室为展示场景。

系统通过两枚实体按键记录区域进出，通过麦克风模块估算环境声音，后端依据采样时间和空间容量生成拥挤率与安静等级。推荐采用可配置的规则加权，用户可以看到距离、安静等级、拥挤率等推荐依据。项目代码可验证的推荐实现见 [RecommendationService](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/recommendation/RecommendationService.java)。

### 1.2 系统总体架构

```mermaid
flowchart LR
    subgraph site["现场局域网 · 实板验证使用 2.4 GHz 热点"]
        parts["进出按键 · DS3231 · MAX9814"]
        esp["ESP32-S3 / FreeRTOS"]
        wifi["Wi-Fi 接入点"]
        parts -->|"GPIO · I²C · ADC"| esp
        esp -->|"MQTT 上行"| wifi
    end
    subgraph svc["服务侧 · 本机联调可与热点同主机"]
        broker["MQTT Broker"]
        api["Spring Boot 服务"]
        db[("MySQL")]
        broker -->|"事件和遥测订阅"| api
        api <-->|"SQL 查询与事务"| db
    end
    subgraph client["用户网络 · 公网或可路由的校园网"]
        android["Android App"]
        web["Vue Web"]
        maps["高德地图服务"]
        android <-->|"地图、定位与地点搜索"| maps
    end
    wifi -->|"内网 MQTT / 跨网按部署配置接入 TLS"| broker
    android <-->|"HTTPS REST · 会话 Cookie"| api
    web <-->|"REST · 部署侧提供 HTTPS"| api
```

设备上报、空间状态计算和 App 查询形成一条单向的业务更新链路。MQTT Broker 负责传输，MySQL 持久化事实记录和业务配置，Spring Boot 在查询时计算空间状态。Android 前台轮询空间数据。当前运行栈由 Broker、后端和 MySQL 组成。

### 1.3 核心功能矩阵

| 端 | 功能 |
| --- | --- |
| 硬件 | 签到签退、空间总人数、DS3231 时间戳、声音估算、周期遥测、断网事件缓存、联网补传、串口诊断。 |
| 后端 | 用户会话、角色控制、空间管理、设备发现与绑定、事件去重、指标有效性、规则推荐、评价审核、运行配置与审计。 |
| Android | 注册登录、高德选点、附近空间筛选、实时指标与离线提示、评价和个人中心、按角色进入管理工作台。 |

### 1.4 开发环境与技术栈

| 模块 | 源码中声明的版本与依赖 |
| --- | --- |
| 固件 | ESP32-S3、ESP-IDF 5.4.4、FreeRTOS、ESP-MQTT、NVS、I²C 与 ADC 驱动。 |
| 后端 | JDK 21、Spring Boot 3.5.7、Spring Security、MyBatis Plus 3.5.14、Paho MQTT 1.2.5、Flyway、MySQL Connector/J。项目本机指南使用 Maven 3.9。 |
| 数据库与 Broker | MySQL、Mosquitto 本机联调脚本。运行实例的具体版本以部署环境为准。 |
| Android | Kotlin 2.2.10、Gradle 9.4.1、AGP 9.2.1、Compose BOM 2026.02.01、Material 3 1.5.0-alpha13。最低 API 24，目标 API 36，编译 SDK 36.1。高德 Android SDK 提供地图、定位与搜索。 |
| Web | Vue 3.5、Vue Router 4、TypeScript 5.9、Vite 7，作为共用服务的辅助入口。 |

参赛展示可以用一台原型设备和一台手机串联按键、服务端记录与空间页面，量化证据的现状见第六章。

<a id="chapter-2"></a>

## 第二章　通信协议与数据规范

### 2.1 设备与云端

| 方向 | MQTT Topic | 发布 QoS | 数据语义 |
| --- | --- | --- | --- |
| 设备上行 | `checkin/<device_id>/events` | 1 | 签到或签退事件。事件先进入 NVS，联网时按序发布。 |
| 设备上行 | `checkin/<device_id>/telemetry` | 0 | 最新人数与声音状态，在线约每 5 秒发送。该通道也提供接收时效依据。 |

固件发布时关闭 Retain。后端分别订阅 `checkin/+/events` 与 `checkin/+/telemetry`，使用持久会话，并检查 Topic 中的设备 ID 与 JSON 字段一致。设备业务状态由实体按键和采集任务产生，Topic 表覆盖现有设备上行接口。

签到报文示例。

```json
{
  "device_id": "AREA_A_001",
  "event_id": "42",
  "timestamp": 1791532800,
  "event_type": "CHECK_IN",
  "headcount_after_event": 12
}
```

遥测报文示例。检测到失效声音读数时，发送 `decibel: null` 与 `sound_valid: false`。

```json
{
  "device_id": "AREA_A_001",
  "timestamp": 1791532805,
  "headcount": 12,
  "decibel": 56.4,
  "sound_valid": true
}
```

- `device_id` 支持 1–64 位字母、数字、下划线和连字符。固件默认从完整 MAC 派生，支持配置指定。
- `event_id` 是正整数的十进制字符串，服务端校验 uint64 边界。事件使用设备上报的变更后绝对人数，后端按 `(device_id, event_id)` 去重。相同编号内容冲突会被拒绝。
- `timestamp` 为 DS3231 提供的 UTC Unix 秒。服务端允许历史补传，依据接收时钟拒绝超前超过 60 秒的记录。
- 固件在 Broker 返回 PUBACK 后尝试移除 NVS 事件。后端在接收事务完成后确认消费；永久协议错误走隔离记录。设备侧确认反映 Broker 收包，落库验证需查询服务端记录。
- 后端另提供两个设备 HTTP POST 入口 `/api/hardware/events` 与 `/api/hardware/telemetry`，接受同类 JSON，返回记录凭证。当前实板链路采用 MQTT。

协议依据见 [固件网络实现](../../../CheckIn/sample_project/main/network.c)、[后端接收实现](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/hardware/HardwareMqttReceiver.java)和[报文字段定义](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/hardware/HardwarePayload.java)。

### 2.2 云端与 App

App 通过 HTTPS REST 调用 `/api` 接口。登录后可查询空间列表、空间详情和公开评价，后台接口按角色授予访问权。分页响应包含数据、总数、页码、页尺寸及查询时间。业务错误返回错误码、可读消息和时间戳。

空间搜索使用 GCJ-02 起点。距离以米表示，拥挤率范围为 0–1，缺失指标为 `null`。后端以 UTC 表示采样时间，界面按本地语境呈现。App 前台约每 5 秒刷新当前页面相关数据；设备离线与读数过期由接口状态及采样时间反馈。核心接口见第四章。

### 2.3 安全与鉴权

| 边界 | 当前实现 |
| --- | --- |
| App 用户 | Spring Security 表单登录建立 Cookie 会话，密码使用 BCrypt。登录前取得 CSRF 请求头和令牌，登录后重新获取。业务写操作携带令牌，退出销毁会话。 |
| 管理角色 | `USER`、`DATA_ADMIN`、`SERVER_ADMIN` 各有接口权限。停用、降权等账号版本变化可使旧会话失效。 |
| MQTT | 固件以设备 ID 作为 ClientID，可配置 Broker 用户名与密码，使用 `mqtts://` 时接入 ESP 证书包校验。Broker 负责接入认证与 Topic ACL，后端再检查消息和绑定设备。现场 Broker 的 ACL 以部署配置为准。 |
| 设备 HTTP | 单独校验 `Authorization: Bearer <token>`，令牌未配置时设备 HTTP 入口返回 503，令牌错误返回 401。Bearer 令牌用于机器接口。 |

配置值和认证源码见 [应用配置](../../../CampusFlow_Last/backend/src/main/resources/application.yml)、[用户安全配置](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/auth/SecurityConfig.java)及[设备 HTTP 鉴权](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/hardware/HardwareSecurity.java)。

<a id="chapter-3"></a>

## 第三章　硬件与固件系统设计

### 3.1 硬件总体方案与物料

样机采用 ESP32-S3 开发板，照片可见 `S3-N16R8` 标识。DS3231 为离线事件提供时间基准，两个机械按键分别代表区域进出，MAX9814 模块提供模拟音频幅度用于环境声音估算。

![图 3-1　CampusFlow 面包板实物原型](assets/prototype.jpg)

| 物料 | 数量 | 用途 |
| --- | ---: | --- |
| ESP32-S3 开发板 | 1 | 主控、Wi-Fi、FreeRTOS。 |
| DS3231 RTC 模块与备用电池 | 1 套 | 断开主供电时维持 RTC 时间。 |
| KY-004 按键模块 | 2 | 分别记录签到、签退。 |
| MAX9814 麦克风模块 | 1 | 采集声音幅度。 |
| 面包板、跳线和供电线 | 1 套 | 原型连接与供电。 |

### 3.2 电源与引脚分配

| 信号 | 默认分配 | 设计记录 |
| --- | --- | --- |
| 开发板供电和外设地线 | 开发板电源输入、共地 | 现场用受控供电，RTC 另有后备电池。量产供电路径与输入规格以板卡资料及实测为准。 |
| 模块信号电平 | 3.3 V | 固件接线说明采用 3.3 V 信号电平。 |
| DS3231 SDA / SCL | GPIO8 / GPIO9 | I²C 地址 `0x68`，仓库接线说明使用约 4.7 kΩ 上拉到 3.3 V。 |
| 签到 / 签退 | GPIO4 / GPIO5 | 配置低电平有效，按键任务完成消抖。 |
| MAX9814 OUT | GPIO1 / ADC1 通道 0 | 采集窗口峰峰值，固件检查削顶和读数异常。 |

启动时固件检查引脚有效性和冲突。换板前需按板级资料复核启动配置、USB、Flash、PSRAM 及外设复用。GPIO 分配以 [Kconfig](../../../CheckIn/sample_project/main/Kconfig.projbuild) 和[接线说明](../../../CheckIn/sample_project/README.md)为准。

### 3.3 固件工程结构与 RTOS 任务

```text
CheckIn/sample_project/
  main/
    main.c           初始化与任务创建
    buttons.c        GPIO 中断通知、双边消抖和事件触发
    rtc.c            DS3231 读取、校时与 I²C 恢复
    sensor.c         ADC、声音估算和读数检查
    state.c          人数、声音快照及 NVS 日志
    network.c        Wi-Fi、SNTP、MQTT、离线补传
    diagnostics.c    硬件自检与串口报告
    config.h         采样时序、队列容量、看门狗等参数
    Kconfig.projbuild 固件构建配置
```

| FreeRTOS 任务 | 优先级 | 主要协作机制 |
| --- | ---: | --- |
| 按键 | 5 | GPIO ISR 通知任务。按下、释放各需稳定 50 ms，长按触发一次。 |
| 声音采集 | 4 | 在约 50 ms 窗口内采样，通过共享状态接口发布最新声音估算及有效标志。 |
| 网络 | 3 | 使用事件组同步 Wi-Fi、MQTT 和校时状态，使用确认队列处理 PUBACK。 |
| 诊断 | 2 | 周期输出 RTC、按键与 ADC 状态。自检构建可在无网络条件下使用。 |

共享人数、声音状态和 NVS 队列通过互斥锁保护。RTC 独立使用锁和 I²C 超时恢复。任务看门狗配置窗口为 10 秒，ESP-IDF 配置启用中断看门狗。 [任务入口](../../../CheckIn/sample_project/main/main.c) · [固件参数](../../../CheckIn/sample_project/main/config.h)

### 3.4 配置、绑定与容错

1. 部署人员通过本机 `menuconfig` 配置 Wi-Fi、Broker、认证参数及可选设备 ID。现场联调使用 Wi-Fi STA 模式。设备配置随专用固件构建交付。
2. 设备首次发来合法报文时，后端记录发现时间。数据管理员在设备管理中选择候选、录入名称并绑定空间，随后在硬件记录页核对数据。
3. 断网时固件先将事件与新人数写入 NVS，成功后才更新内存。事件队列容量为 128，恢复连接后逐条发送。队列满、RTC 时间无效或持久化失败时，固件输出拒绝原因并保持原人数。
4. Wi-Fi 重试从 1 秒指数退避至 30 秒。MQTT 自动重连，在途事件确认超时可重建客户端并从 NVS 重发。I²C 读取超时后尝试总线重置和单次重试。
5. NTP 用于校准 DS3231，业务取时始终读取 RTC。有效 RTC 可支持离线事件，环境遥测只发送最新状态。

<a id="chapter-4"></a>

## 第四章　后端服务系统设计

### 4.1 分层与工程结构

Controller 校验输入并约束 API 契约，Service 承担事务、权限上下文与业务规则，Mapper 和 JdbcTemplate 访问 MySQL。MQTT 接收器与设备 HTTP 入口共用 `HardwareService`，两类入口采用各自的接入校验。Flyway 在新库上按版本应用正式迁移。

```text
CampusFlow_Last/
  backend/src/main/java/com/campusflow/
    auth/            注册、认证、账号与会话版本
    hardware/        MQTT、设备 HTTP、发现、绑定、上报记录
    status/          空间数据状态与异常记录检查
    space/           空间档案和开放时间
    recommendation/  查询、筛选、推荐和详情
    review/          用户评价、审核与公开汇总
    system/          运行配置、概况与审计
    map/             Web 高德代理
    common/          业务异常与统一响应
  database/real-migrations/
  frontend/
```

### 4.2 数据库设计

```mermaid
erDiagram
    SYS_USER ||--o{ SPACE_REVIEW : 提交
    SYS_USER o|--o{ SPACE_REVIEW : 审核
    STUDY_SPACE ||--o{ SPACE_REVIEW : 接收
    STUDY_SPACE o|--o| HARDWARE_DEVICE : 绑定
    STUDY_SPACE ||--o{ HARDWARE_RECORD : 归属
    HARDWARE_DEVICE ||..o{ HARDWARE_RECORD : 按设备标识关联
```

图中设备与上报记录按逻辑标识关联，记录表对空间 ID 建立外键。发现、隔离、运行配置和日志属于辅助表。

| 表 | 核心字段与类型 | 约束和用途 |
| --- | --- | --- |
| `sys_user` | `id BIGINT`、`username VARCHAR(64)`、`password_hash VARCHAR(100)`、`role VARCHAR(24)`、`enabled BOOLEAN`、`version BIGINT` | ID 主键，用户名唯一。版本关联会话有效性。 |
| `study_space` | `id BIGINT`、`name VARCHAR(100)`、`type VARCHAR(32)`、`address VARCHAR(200)`、`latitude/longitude DOUBLE`、`capacity INT`、`open_time/close_time VARCHAR(5)`、`open_days VARCHAR(20)`、`coordinate_system VARCHAR(16)` | ID 主键，容量正数。保存坐标、设施、开放时间与启用状态。 |
| `hardware_device` | `id BIGINT`、`device_id VARCHAR(64)`、`name VARCHAR(100)`、`space_id BIGINT`、`enabled BOOLEAN`、`version BIGINT` | ID 主键，设备标识唯一，`space_id` 可空且唯一。每个空间最多绑定一台。 |
| `hardware_record` | `id BIGINT`、`device_id VARCHAR(64)`、`space_id BIGINT`、`event_id VARCHAR(20)`、`event_sequence DECIMAL(20,0)`、`headcount BIGINT`、`decibel DOUBLE`、`sampled_at/received_at DATETIME(6)` | ID 主键，`(device_id,event_id)` 唯一。按空间与采样、接收时间建立索引。记录声音来源有效性、人工核验标志和原因。 |
| `hardware_discovery` | `device_id VARCHAR(64)`、`first_seen/last_seen DATETIME(6)` | 设备标识主键，记录尚待录入的候选。 |
| `hardware_rejection` | `id BIGINT`、`topic VARCHAR(200)`、`payload VARCHAR(8192)`、`error_code VARCHAR(64)`、`received_at DATETIME(6)` | ID 主键，用于隔离和追查无法接受的消息。 |
| `space_review` | `id BIGINT`、`user_id/space_id BIGINT`、`environment_score/facility_score INT`、`status VARCHAR(20)`、`version BIGINT` | 用户与空间组合唯一。评分 1–5，按公开查询和审核队列需求建立索引。 |
| `system_config` | `config_key VARCHAR(64)`、`config_value VARCHAR(1000)`、`updated_at DATETIME(6)`、`version BIGINT` | 配置键主键，保存运行参数。 |
| `audit_log` | `id BIGINT`、`actor/action VARCHAR(64)`、`target VARCHAR(100)`、`result VARCHAR(16)`、`occurred_at DATETIME(6)` | ID 主键，保存管理操作及其结果。 |

数据库还包含用于账号管理并发保护的 `account_management_lock`。字段默认值、检查条件、外键和索引以第九章的 SQL 为准。

### 4.3 设备在线、指标时效与推荐

- **接入状态。** 合法报文可使未录入的设备进入发现列表。管理员绑定并启用后，服务保存后续事实。已有上传历史的设备受换绑和解绑限制。
- **在线状态。** 设备已启用、存在接收记录且最近接收时间仍在有效期内时为 `ONLINE`，其他情况为 `OFFLINE`。迁移默认有效期 30 秒，判定依据为后端实际接收时间。
- **读数状态。** 数据时效看采样时间，旧事件补传可更新接收时间但仍保留原采样时间。人数为最新有效的绝对人数，超过空间容量或被标记异常时返回未知。噪声读取最新遥测，离线、过期或无效时按状态显示。有效时在默认 60 秒统计窗口内取中位数计算典型噪声。
- **推荐。** 依次筛选启用状态、已确认的 GCJ-02 坐标、类型、设施、开放时段及距离。安静和拥挤阈值仅由有效指标满足。默认评分权重为距离 30%、安静 30%、空闲 25%、设施 15%，管理员可调整。预计到达时段用于开放时间判断，实时读数仍代表当前。设备离线与过期通过页面提示反馈。
- **评价。** 创建或修改进入待审核，通过后进入公开列表，用户可撤回。评价、审核、账号和运行配置使用 `expectedVersion` 防止并发覆盖，设备更新使用 `version`。

见 [状态计算源码](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/hardware/HardwareService.java)、[空间推荐源码](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/recommendation/RecommendationService.java)和[评价业务源码](../../../CampusFlow_Last/backend/src/main/java/com/campusflow/review/ReviewService.java)。

### 4.4 核心 API 摘要

| 方法与路径 | 主体 | 主要入参 | 主要响应 |
| --- | --- | --- | --- |
| `GET /api/auth/csrf` | 匿名可用 | 无 | `headerName`、`token`。 |
| `POST /api/auth/register` | 匿名，需会话与 CSRF | 用户名、密码，JSON | HTTP 201，创建普通用户。 |
| `POST /api/auth/login` | 匿名，需会话与 CSRF | 用户名、密码，表单编码 | 用户名与会话 Cookie。 |
| `GET /api/auth/me` | 已登录 | 无 | 当前账号和角色。 |
| `POST /api/auth/logout` | 已登录 | CSRF | HTTP 204，结束会话。 |
| `GET /api/spaces` | 已登录 | 必填起点经纬度，可选名称、设施、开放时段、排序和分页参数 | 分页空间卡、推荐理由、状态和提示。 |
| `GET /api/spaces/{id}` | 已登录 | 空间 ID、起点经纬度 | 空间详情与当前状态。 |
| `GET /api/spaces/{spaceId}/reviews` | 已登录 | 空间 ID、分页参数 | 审核通过的评价和汇总。 |
| `PUT /api/user/reviews/{spaceId}` | 普通用户 | 评分、内容、`expectedVersion` | 已提交评价。 |
| `POST /api/user/reviews/{spaceId}/withdraw` | 普通用户 | `expectedVersion` | 撤回后的评价。 |
| `GET /api/data/hardware-devices/candidates` | 数据管理员 | 无 | 设备候选与最近发现时间。 |
| `POST /api/data/hardware-devices` | 数据管理员 | 设备 ID、名称、空间、启用状态 | 设备列表。 |
| `PUT /api/data/hardware-devices/{id}` | 数据管理员 | 设备属性、当前 `version` | 更新后的设备列表。 |
| `GET /api/data/hardware-records` | 数据管理员 | 设备、空间、事件类型及分页条件 | 原始记录分页。 |
| `POST /api/data/reviews/{id}/decision` | 数据管理员 | 审核动作、理由、`expectedVersion` | 变更后的评价。 |
| `GET /api/system/overview` | 服务器管理员 | 无 | 服务、账号、空间与设备统计。 |
| `GET /api/system/config`、`PUT /api/system/config` | 服务器管理员 | 更新时提交指标时效、统计窗口、推荐权重及 `expectedVersion` | 当前或更新后的配置。 |
| `GET /api/system/logs` | 服务器管理员 | 操作者、动作、日期与分页 | 审计日志分页。 |
| `POST /api/hardware/events`、`POST /api/hardware/telemetry` | 设备 HTTP 凭证 | 第二章报文与 Bearer 令牌 | `recordId`、`spaceId`、`deviceId`、`duplicate`。 |

相关字段见 [硬件接口](../../../CampusFlow_Last/docs/contracts/hardware-api.md)、[评价接口](../../../CampusFlow_Last/docs/contracts/reviews-api.md)、[注册接口](../../../CampusFlow_Last/docs/contracts/registration-api.md)和[系统管理接口](../../../CampusFlow_Last/docs/contracts/system-admin-api.md)。

<a id="chapter-5"></a>

## 第五章　移动端 App 系统设计

### 5.1 架构与状态管理

Android 使用 Kotlin、Jetpack Compose 与 ViewModel。Activity 启动主题及认证路由，登录后根据角色显示底部入口。ViewModel 管理筛选、导航、详情、分页和编辑草稿，Repository 负责 HTTP 与解析。App 进程内维护 Cookie 与 CSRF，会话失效回到登录页。页面进入前台才轮询，切入后台时 Android 生命周期会取消轮询任务。

```text
app/src/main/java/com/campus/
  MainActivity.kt
  auth/       登录注册、HTTP 会话、认证状态
  spaces/     找空间、选点、详情、评价、个人中心
  admin/      数据管理员和服务器管理员工作台
  ui/theme/   深浅色主题、排版、间距和交互组件
```

### 5.2 页面交互与异常态

| 页面 | 正常流程 | 中间态与异常态 |
| --- | --- | --- |
| 登录／注册 | 输入账号与密码，登录后读取角色。 | 提交锁定按钮，错误就地提示，超时可重试。会话失效后清理业务状态并回到登录。 |
| 找空间／选点 | 从地图、地点搜索或前台定位选定起点，再按条件找空间。 | 缺起点时给出明确入口。地点输入防抖。定位未授权时可继续搜索和手动选点，地图或网络失败提供反馈。 |
| 搜索列表 | 查看空间名称、直线距离、开放状态、人数与环境，可下拉刷新或翻页。 | 区分加载、无匹配结果和失败重试。保留已有条目时间信息，过期读数转为未知。 |
| 空间详情 | 查看容量、位置、开放时段、环境、公开评价。 | 设备离线时仍展示空间资料，实时区域显示离线或未知。 |
| 评价与管理编辑 | 加载服务端版本，保存草稿、评价、审核或管理操作。 | 保存期间防重复提交。发生版本冲突时保留草稿并提示重新加载，网络异常按服务响应提示。 |

| 选择起点前 | 查询结果 | 空间详情离线态 |
| --- | --- | --- |
| ![找空间等待用户选择起点](assets/space-origin-required.jpg) | ![以第一图书馆为起点的附近空间列表](assets/space-results.jpg) | ![101 教室详情显示设备离线和人数未知](assets/space-detail-offline.jpg) |

图 5-1 至图 5-3 由项目方提供。101 教室画面同时保留地址、开放时间和容量。界面实现见 [页面路由](../../app/src/main/java/com/campus/spaces/CampusRoute.kt)、[空间 ViewModel](../../app/src/main/java/com/campus/spaces/CampusViewModel.kt)和[管理 ViewModel](../../app/src/main/java/com/campus/admin/AdminViewModel.kt)。

### 5.3 客户端权限

| 权限 | 使用场景 |
| --- | --- |
| `INTERNET` | 访问业务 API 和地图服务。 |
| `ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` | 为网络及地图相关能力提供连接状态。 |
| `ACCESS_COARSE_LOCATION`、`ACCESS_FINE_LOCATION` | 用户在选点页发起前台定位时使用。地点搜索和手动选点仍可独立使用。 |

权限由 [AndroidManifest.xml](../../app/src/main/AndroidManifest.xml) 声明。设备网络配置由部署人员完成，用户端应用权限集中于网络访问和前台选点。

<a id="chapter-6"></a>

## 第六章　系统联调与量化测试报告

### 6.1 端到端联调链路

```mermaid
sequenceDiagram
    actor U as 使用者
    participant E as ESP32-S3
    participant B as MQTT Broker
    participant S as Spring Boot
    participant D as MySQL
    participant A as Android App
    U->>E: 按下实体签到键
    E->>E: 消抖、读 RTC、提交 NVS
    E->>B: 发布事件 QoS 1
    par Broker 发布确认
        B-->>E: PUBACK
    and 后端接收与事务
        B->>S: 投递事件
        S->>D: 核对绑定及事件序号，写入记录
        D-->>S: 事务完成
        S-->>B: 确认消费
    end
    A->>S: 前台轮询空间详情
    S->>D: 读取记录并计算状态
    S-->>A: 人数、声音状态与采样时间
    A->>A: 刷新界面
```

2026 年 11 月 4 日固件记录表明，原型通过 2.4 GHz 热点连接 MQTT，NTP 校准 DS3231 后，按键签到、签退及约每 5 秒的遥测进入真实 MySQL，并可从查询接口读取。项目提供的 Android 截图展示选点前、查询结果和详情离线三个界面状态。 [实板联调记录](../../../CheckIn/sample_project/README.md)

### 6.2 已有验收证据

| 验收项 | 已有记录 | 证据边界 |
| --- | --- | --- |
| 实板联网与校时 | 固件记录记载热点接入、MQTT 连接与 DS3231 校准。 | 现场固件和服务联通。 |
| 实板事件和遥测 | 固件记录记载签到、签退及定时遥测写入真实 MySQL，可由查询接口读取。 | 上报、落库、接口查询可用。 |
| Android 真实选点 | App README 记载高德 Key 绑定修正后，真实地址搜索、地图渲染、模拟器定位选点通过。 | 高德及选点路径。 |
| Android 构建和基础回归 | App README 的历史记录列出构建、23 项单元测试与 3 项认证界面测试通过。 | 对应记录版本的客户端验证。 |
| 后端硬件规则 | 后端阶段记录列出 9 项针对性硬件接收测试通过。当前源码包含去重、绑定、异常读数与旧事件补传测试。 | 自动化测试覆盖，现场结果见实板记录。 |
| 界面状态 | 项目方提供三张界面截图，见第五章。 | 截图证明所展示的界面状态。 |

见 [App 验收记录](../../README.md)、[后端阶段记录](../../../CampusFlow_Last/docs/progress.md)和[后端硬件测试源码](../../../CampusFlow_Last/backend/src/test/java/com/campusflow/hardware/HardwareReceptionTest.java)。本次说明书整理核对了源文件与现有资料，验收结果均引用其原始记录。

### 6.3 联调相关配置参数

| 参数 | 源码配置 |
| --- | ---: |
| 按键稳定消抖时间 | 50 ms |
| 固件遥测周期 | 5 秒 |
| App 前台刷新周期 | 5 秒 |
| Wi-Fi 重连退避上限 | 30 秒 |
| NVS 离线事件队列容量 | 128 条 |

依据 [固件参数](../../../CheckIn/sample_project/main/config.h)、[网络重连逻辑](../../../CheckIn/sample_project/main/network.c)和 [App 刷新逻辑](../../app/src/main/java/com/campus/spaces/CampusRoute.kt)。

### 6.4 工程问题复盘与排查

| 工程问题 | 已有证据或成因 | 当前处理 |
| --- | --- | --- |
| 高德搜索或定位选点失败 | App README 记录修正高德 Key 签名绑定后，地址搜索、地图渲染、模拟器定位选点验收通过。 | 包名与实际签名 SHA-1 配套注册。定位失败时保留搜索和手动选点。 |
| 旧事件在重连后补传 | 事件按原 RTC 采样时间入库，网络重投也可能携带相同序号。 | 以设备 ID 和序号保证幂等。当前人数按采样时间选取，同秒事件按序号排序，接收时间单独用于在线判定。 |
| 空间开放时设备仍显示离线 | 开放时段来自空间档案，设备在线由实际接收记录的时效决定。 | 详情继续显示开放时间、位置和容量，人数与环境分别提示未知或离线，如第五章截图所示。 |
| 环境声音读数受安装条件影响 | 原型使用带自动增益的 MAX9814 与峰峰值估算。 | ADC 异常和削顶通过有效标志上报。 |

<a id="chapter-7"></a>

## 第七章　部署与开发运维指南

本章面向部署人员。现场复现按数据库与 Broker、Spring Boot、设备及绑定、Android 的顺序进行。运行端点与凭证由部署环境提供。

### 7.1 服务端部署

1. 安装 JDK 21、Maven 3.9 和 MySQL，准备局域网可达的 MQTT Broker。Windows 项目脚本使用 Mosquitto，需要先准备本机 Broker 配置及凭证。
2. 从后端仓库根目录执行初始化脚本，创建 `campusflow` 数据库和应用专用账号。脚本交互读取管理员凭据，并生成后端本机配置。
3. 编译后端，按实际 Broker 配置接收端。后端启动时 Flyway 自动加载正式迁移。首次启动根据脚本提示创建服务器管理员。
4. 由服务器管理员创建数据管理员账号。由数据管理员核实空间坐标、容量和开放时间，并依照实际调查启用空间。
5. 准备供 Android 访问的 HTTPS 入口。部署时核对地址、证书及网络路由，避免手机访问到独立的本机回环地址。

后端仓库根目录的 Windows 复现命令如下。

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\initialize-real-database.ps1
mvn -f .\backend\pom.xml clean verify
```

采用项目本机 Mosquitto 时，在单独终端启动 Broker。脚本读取 `backend/data/checkin-broker/mosquitto.conf`，实际路径由脚本确认。

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\start-mqtt-local.ps1
```

再在后端仓库根目录启动应用。

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\start-backend-local.ps1
```

| 配置项 | 含义及来源 |
| --- | --- |
| `CF_DB_URL`、`CF_DB_USER`、`CF_DB_PASSWORD` | 部署环境的 MySQL 连接。脚本生成的 `backend/data/mysql-local.properties` 用于本机启动。 |
| `CF_PORT` | 普通启动时的服务端口，默认 8080。本机启动脚本显式传递 8080。 |
| `CF_CHECKIN_MQTT_ENABLED`、`CF_CHECKIN_MQTT_URI` | 接收开关和 Broker 地址。 |
| `CF_CHECKIN_MQTT_CLIENT_ID`、`CF_CHECKIN_MQTT_USERNAME`、`CF_CHECKIN_MQTT_PASSWORD` | 后端订阅端身份，固定 ClientID 用于持久会话。 |
| `CF_CHECKIN_HTTP_TOKEN` | 可选的设备 HTTP 令牌。 |
| `CF_ADMIN_USERNAME`、`CF_ADMIN_PASSWORD` | 首次服务器管理员初始化所需值，本机脚本交互注入。 |

Broker 侧为设备和后端分配对应的发布、订阅权限。设备端和后端接收端分别使用各自可达的 Broker 地址。现场导出日志时，使用非敏感的设备 ID 和事件号核查从 Broker 到 MySQL 的接收记录。 [数据库初始化](../../../CampusFlow_Last/scripts/initialize-real-database.ps1) · [后端启动脚本](../../../CampusFlow_Last/scripts/start-backend-local.ps1) · [Broker 启动脚本](../../../CampusFlow_Last/scripts/start-mqtt-local.ps1)

### 7.2 固件编译、烧录与诊断

使用 ESP-IDF 5.4.4，进入 `CheckIn/sample_project`。本机启动脚本绑定本机 SDK 安装路径，迁移到其他机器时先核对该路径。通过配置菜单选择实际使用的网络参数。装机网络联调需关闭 `Hardware test mode`，独立硬件检查可开启该模式。

```powershell
$env:PYTHONUTF8 = '1'
.\idf544.ps1 menuconfig
.\idf544.ps1 build
.\idf544.ps1 -p COM7 flash monitor
```

`COM7` 是命令示例，执行时填写实际串口。部署配置和固件可能包含设备凭证，参赛附件只收录通用源码、配置说明与脱敏记录。

| 现象或串口日志 | 检查入口 |
| --- | --- |
| `RTC COMM_FAIL` | 查看模块供电、共地、GPIO8/9 的 I²C 接线及上拉。 |
| `RTC TIME_UNTRUSTED` | 核对 RTC 备用电源与首次联网校时，确认时间恢复有效后再测试按键。 |
| `PRESSED`、`RELEASED` 已出现，事件仍被拒绝 | 查阅 RTC 状态、NVS 提交结果和离线队列容量。 |
| 无 MQTT 上报 | 核对是否为硬件自检构建、Wi-Fi 是否已获取地址、Broker 是否可达、设备 ID 与认证参数是否匹配。 |
| `ADC_ABNORMAL` 或信号变化过低 | 检查 ADC 通道、信号线和模块供电，再用可控声音检查响应变化。 |

详细步骤见 [固件工程指南](../../../CheckIn/sample_project/README.md)。

### 7.3 Android 编译、安装与打包

在 App 根目录使用支持本项目 Gradle Wrapper 与 Android SDK 36.1 的 Android Studio/JDK 环境。安装 Android SDK 后，按实际签名配置高德包名 `com.campus` 和 SHA-1。高德 Key 优先读取 Gradle 属性 `AMAP_ANDROID_KEY`，其次读取同名环境变量，再读取 `local.properties` 中的 `amap.android.key`。

Android 后端地址由 [app/build.gradle.kts](../../app/build.gradle.kts) 的 `BACKEND_BASE_URL` 在构建时注入。切换部署地址时按现场 HTTPS 源修改并重新构建。当前清单禁用明文网络。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:assembleDebugAndroidTest
.\gradlew.bat :app:assembleRelease
```

调试 APK 位于 `app/build/outputs/apk/debug/`。交付可安装的 Release APK 时，为正式包配置发布签名，并使用对应的高德签名指纹。需要连接真实验收账号的测试按 App README 配置设备私有测试资料。 [App 构建与测试说明](../../README.md)

<a id="chapter-8"></a>

## 第八章　终端用户使用手册

### 8.1 硬件通电

1. 将原型安装在对应空间的出入口附近，使两枚按键便于识别和触达。
2. 接通已由现场管理员准备好的电源，确认装置完整、接线无松动。
3. 等待现场管理员在设备管理页面看到设备状态及最近接收时间。完成确认后，请按现场标识使用签到键和签退键。

### 8.2 注册、登录和设备绑定

普通用户打开 CampusFlow，进入注册页，设置用户名和密码。注册完成后返回登录页，输入账号信息。查找空间时选择地图上的起点，或者使用当前定位。拒绝定位授权后可继续用地点搜索选点。

设备网络由现场人员在交付前配置。数据管理员登录后，依次进入「管理」「设备管理」，从候选设备中选择对应设备，核对设备标识和空间名称，启用并保存。首次绑定后可核查最近接收时间。普通用户打开相关空间即可查看采集状态。

### 8.3 日常查看与评价

- 进入空间时按一次签到键，离开时按一次签退键。
- 在「找空间」选定起点后可按教室、自习室等类型浏览，也可使用筛选按钮限制距离、开放条件和设施。
- 打开空间详情查看人数、环境、容量和开放时间。人数显示「未知」时，当前页面无法确认在场人数。
- 使用后可提交环境及设施评价。在「评价」中查看本人记录和审核状态，也可修改或撤回。

### 8.4 状态提示与自助排查

原型的业务状态以 App 页面和管理员页面的提示为准。

| 看到的情况 | 可做的操作 |
| --- | --- |
| 一直提示选择起点 | 点击「设置起点」或「选择起点」，在地图上选定地点并确认。 |
| 有空间资料，人数未知或环境离线 | 稍后刷新一次。若持续显示，请把空间名称与出现时间告知现场管理员。 |
| 没有符合条件的空间 | 重新核对起点、空间类型、开放时间和筛选距离，按需求放宽条件。 |
| 登录失败或会话过期 | 核对账号和网络，按提示重新登录。 |
| 刚按键，页面人数暂时未变 | 保持页面打开等待刷新。持续不更新时，向管理员提供空间名称与按键时间。 |

<a id="chapter-9"></a>

## 第九章　附录

### 9.1 仓库与本次核对版本

| 模块 | 仓库 | 本地分支与提交 |
| --- | --- | --- |
| Android | [CampusFlowApp](https://github.com/yx9926/CampusFlowApp.git) | `main` · `e051362` |
| Java 后端与 Web | [CampusFlow_Last](https://github.com/suoyi127/CampusFlow_Last) | `codex/cloud-admin-space-filters` · `f8ba5c4` |
| 固件 | [CampusHardware](https://github.com/yx9926/CampusHardware.git) | `main` · `489d88a`，本地实板工程 `CheckIn/sample_project`。 |

### 9.2 实物与工程图档索引

- [面包板原型实物](assets/prototype.jpg)
- [项目接线说明](../../../CheckIn/sample_project/README.md)
- [固件引脚配置](../../../CheckIn/sample_project/main/Kconfig.projbuild)
- [起点选择](assets/space-origin-required.jpg)、[空间列表](assets/space-results.jpg)、[离线详情](assets/space-detail-offline.jpg)

### 9.3 完整数据库脚本

附录提供 Flyway 正式迁移的完整 SQL 副本，部署时使用后端构建中自动打包的原始迁移文件。按版本顺序执行。

| 版本 | 文件 | 内容 |
| --- | --- | --- |
| V1 | [完整建表与默认参数](sql/V1__real_schema.sql) | 账号、空间、评价、硬件记录、设备、候选、隔离、配置及审计。 |
| V2 | [第一教学楼档案](sql/V2__hnust_first_teaching_building.sql) | 导入以楼层、房号组织的真实空间档案，预置状态为待核实。 |
| V3 | [第一教学楼坐标补充](sql/V3__hnust_first_teaching_building_coordinates.sql) | 为符合条件的一教档案更新楼栋 GCJ-02 坐标，保留开放时段核实事项。 |
| V4 | [用户学习画像](sql/V4__user_study_profile.sql) | 保存评价偏好、画像版本及任务重试状态。 |
| V5 | [空间资料版本](sql/V5__space_version.sql) | 为并发编辑提供版本校验，初始版本为 1。 |

### 9.4 开源组件、第三方服务和证据索引

- 固件使用 ESP-IDF、FreeRTOS、ESP-MQTT，组件与声明通过 ESP-IDF 版本对应的源文件核对。
- 后端依赖 Spring Boot、Spring Security、MyBatis Plus、Paho、Flyway 和 MySQL Connector/J。完整依赖见 [pom.xml](../../../CampusFlow_Last/backend/pom.xml)。
- Android 使用 AndroidX、Compose、Android 测试库与高德 SDK。高德地图、定位与搜索按其服务配置接入，依赖见 [版本目录](../../gradle/libs.versions.toml)和 [App 构建定义](../../app/build.gradle.kts)。
- 原型与三张 App 图片为项目方提供的截图和照片。实板联调记录和客户端验收证据见第六章。
