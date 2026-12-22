# MES-MAX · 面向 CNC 数控加工行业的制造执行系统

> 面向 CNC 数控加工 / 精密机加车间的开源 MES：工单排产、车间触屏报工、首件/巡检/终检与 SPC、刀具寿命、设备维保、序列号正反向追溯、OEE 看板与 SSE 实时监控；Spring Boot 3 + Vue 3 自研 HMI 风格界面，H2 开箱即跑 / MySQL + Docker 一键部署，MIT 开源。
>
> 前端为**自研工业化界面（HMI/SCADA 风格）**，不使用任何通用后台模板与通用 AI 界面组件库。
>
> 🌐 **项目展示页**：<https://zylcyl.github.io/mes-max/>
>
> ⚠️ **数据说明**：默认启动会写入**演示主数据**、生成**14 天演示业务流水**，并由**设备采集模拟器**生成机台实时数据；这些数据仅用于演示和回归测试。真实数据如何接入、哪些接口可用于真实业务、哪些只是演示/模拟数据，见 [六、数据来源：演示数据与真实数据接入](#六数据来源演示数据与真实数据接入)。
>
> 注意：此项目为个人学习项目，**未经过真实车间落地验证**，仅供参考，有兴趣可以给个 star~谢谢。

---

## 一、项目定位

面向中小型**数控加工企业**（CNC 车削 / 铣削 / 加工中心 / 磨削 / 线切割 / 电火花）的车间级生产执行系统，
解决以下现场问题：

| 现场问题 | MES-MAX 的解决方式 |
|---|---|
| 工单靠纸质流转，进度不可见 | 生产订单 → 工序任务 → 派工单全流程电子化，状态实时闭环 |
| 机台在干什么、干多久没人知道 | 设备联网采集 + 状态机（运行/待机/停机/报警/离线）+ 实时看板 |
| 排产靠班组长脑袋 | 有限产能排产（机台负荷 + 交期 + 优先级）与甘特图排产 |
| 报工靠下班补填工票，工时不准 | 车间触屏报工终端，开工/报工/完工即时落库，自动算 OEE |
| 刀具寿命失控，崩刃撞机才发现 | 刀具台账 + 累计寿命预警 + 刃磨/对刀记录 |
| 首件不做，批量报废 | 首件检验 + 巡检 + 不合格品闭环（返工/返修/让步/报废） |
| 客户要追溯，查不出哪台机哪把刀 | 序列号/批次级正反向全程谱系追溯 |
| 设备点检保养靠纸表 | 点检项目、保养计划、故障台账、MTTR/MTBF |

## 二、技术栈

| 层次 | 技术选型 |
|---|---|
| 后端框架 | Spring Boot 3.2 · JDK 17 |
| 持久层 | MyBatis-Plus 3.5 |
| 数据库 | H2（内置，开箱即跑） / MySQL 8（生产） |
| 鉴权 | 自研无依赖 JWT（HMAC-SHA256）+ 拦截器权限校验 |
| 实时推送 | SSE（Server-Sent Events）实时看板与设备数据流 |
| 前端框架 | Vue 3 + Vite 5 + Pinia + Vue Router |
| 图表 | ECharts 5（仪表盘 / 趋势 / 甘特 / SPC） |
| UI 体系 | **自研工业化设计系统 `ind-*`**（深色钢材 + 青色高亮 + 等宽数字 + 斜切角面板） |

> 前端**不引入 Element Plus / Ant Design / Arco 等通用组件库**，全部为自研的工业控件，
> 视觉语言对标车间 HMI / SCADA / 安灯看板，而非互联网后台。

## 三、目录结构

```
mes-max/
├── docs/                          设计与调研文档
│   ├── 01-GitHub同类系统调研报告.md
│   ├── 02-需求规格与功能架构.md
│   ├── 03-技术架构与数据库设计.md
│   ├── 04-工业化UI设计规范.md
│   ├── 05-接口文档.md
│   ├── 06-部署运行手册.md
│   └── 07-测试与验收报告.md
├── sql/
│   ├── schema.sql                 建表脚本（H2 / MySQL 通用，随程序自动执行）
│   ├── seed-data.sql              CNC 车间主数据种子
│   ├── upgrade-data.sql           已有库增量主数据迁移（幂等，启动时自动执行）
│   └── README.md                  脚本分工说明
├── backend/                       Spring Boot 3 后端
│   └── src/main/java/com/mesmax/
│       ├── common/                统一响应、异常、JWT、拦截器、分页
│       ├── auth/                  登录鉴权、用户角色
│       ├── masterdata/            车间/工作中心/机床/物料/BOM/工艺路线
│       ├── production/            订单/工序任务/派工/报工/停机/安灯
│       ├── quality/               检验/不合格品/SPC
│       ├── tooling/               刀具台账/寿命/刃磨
│       ├── equipment/             点检/保养/故障
│       ├── trace/                 谱系追溯
│       ├── board/                 车间看板 / 设备采集模拟器（可替换为真实网关）/ SSE 推送
│       └── report/                OEE / 产量 / 质量 / 工时统计
├── frontend/                      Vue 3 工业化前端
│   └── src/
│       ├── design/                自研工业化设计系统（CSS 变量 + 组件）
│       ├── components/ind/        工业控件（Panel/Table/Led/Gauge/KPI/...）
│       ├── views/                 各业务页面
│       ├── api/                   接口封装
│       └── stores/                Pinia 状态
└── docker-compose.yml             一键部署（MySQL + 后端 + Nginx 前端）
```

## 四、快速启动

### 1. 后端（默认 H2，零依赖，开箱即跑）

```bash
cd backend
mvn spring-boot:run
```

启动后：

- 接口地址：`http://localhost:8080/api`
- H2 控制台：`http://localhost:8080/api/h2-console`（JDBC URL `jdbc:h2:file:./data/mesmax;MODE=MySQL;DATABASE_TO_LOWER=TRUE`，用户 `sa`，密码 `mesmax`）
  > 控制台仅在 `h2` profile 下自动装配、且只允许本机访问；生产请用 `mysql` profile（不会开启控制台）。
- 首次启动自动建表 + 灌入演示主数据 + 生成 14 天演示业务流水 + 启动设备采集模拟器（见第六节，真实环境需关闭演示数据与模拟器）

若改用 MySQL：

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=mysql
```

接入真实数据时关闭演示流水与模拟器（可配合 `mysql` profile）：

```bash
java -jar backend/target/mes-max-backend.jar \
  --spring.profiles.active=mysql \
  --mes-max.demo-data.enabled=false \
  --mes-max.simulator.enabled=false
```

### 2. 前端

```bash
cd frontend
npm install
npm run dev
```

浏览器打开 `http://localhost:5173`。

### 3. 默认账号

| 账号 | 密码 | 角色 | 典型使用场景 |
|---|---|---|---|
| `admin` | `mes123456` | 系统管理员 | 全部功能 |
| `planner` | `mes123456` | 计划员 | 订单、排产、派工 |
| `operator` | `mes123456` | 操作工 | 车间报工终端 |
| `quality` | `mes123456` | 质检员 | 检验、不合格品 |
| `keeper` | `mes123456` | 刀具库管 | 刀具台账、刃磨 |
| `device` | `mes123456` | 设备工程师 | 点检、保养、故障 |
| `board` | `mes123456` | 看板浏览 | 只读大屏 |

> 口令在库中以 **BCrypt 哈希**存储（`sql/seed-data.sql` 里写的就是哈希，全链路无明文），
> 任何接口都不会回吐口令字段。历史库若还留着明文，会在该账号首次登录成功时自动升级为哈希，
> 升级前启动日志里会有一条明文口令告警。
>
> 登录失败按账号节流（默认窗口 300 秒内失败 8 次即临时锁定），并可在
> `application.yml` / 环境变量里调整（`MES_DEFAULT_PASSWORD`、`MES_LOGIN_MAX_FAILURES`、`MES_LOGIN_FAILURE_WINDOW`）。

## 五、功能地图

```
车间实时看板 ─┬─ 机台状态矩阵 / 实时告警 / 产量节拍 / OEE 仪表 / 安灯呼叫
             └─ SSE 秒级推送
设备监控   ──── 主轴转速·进给·负载·坐标·程序号·刀具号 实时曲线与状态机
生产管理   ─┬─ 生产订单（工单）管理
            ├─ 有限产能排产（机台负荷 + 甘特图）
            ├─ 工序任务派工
            ├─ 车间报工终端（触屏）
            └─ 停机 / 换刀 / 换型记录
质量管理   ─┬─ 首件·巡检·终检（检验项变更回退待判定，终检 PASS 且同工序无未通过终检单才放行）
            ├─ 检验记录完工锁定，通用保存/更新不可改写判定结论与检验归属
            ├─ 不合格品闭环（返工/返修/让步/报废）
            └─ SPC 关键尺寸 CPK
刀具管理   ─┬─ 刀具台账与位置
            ├─ 寿命累计与预警
            └─ 刃磨 / 对刀记录
设备管理   ─┬─ 点检项目与记录
            ├─ 保养计划与工单
            └─ 故障台账 MTTR / MTBF
追溯       ──── 序列号 / 批次 正反向全程追溯
统计报表   ──── OEE / 产量 / 合格率 / 工时 / 设备利用率
界面主题   ──── 深色（车间默认）/ 浅色白色背景，一键切换并记忆，图表同步换色
系统管理   ──── 用户·角色·权限·操作日志·主数据（机床/物料/BOM/工艺路线）
```

## 六、数据来源：演示数据与真实数据接入

> **默认启动是演示模式**，方便零依赖运行、答辩展示与回归测试。演示数据与真实数据共用同一套表结构与接口契约：关闭演示生成器并录入真实数据后，看板、OEE、追溯、报表会自动基于真实数据计算。

### 6.1 哪些是演示 / 模拟数据

| 数据内容 | 代码 / 文件 | 默认行为与开关 | 说明 / 真实环境处理 |
|---|---|---|---|
| 演示主数据、默认账号 | [`sql/seed-data.sql`](sql/seed-data.sql) | `sys_user` 为空（空库首次启动）时自动执行 | 12 台示例机床、物料/BOM、工艺路线、客户、员工、班次、刀具台账、点检项、保养计划、毛坯批次及 7 个默认账号。属于**示例主数据**，真实部署应替换为本厂数据并修改/停用默认账号。当前没有单独的 seed 关闭开关，空库启动会自动灌入这份最小初始库。 |
| 增量主数据 | [`sql/upgrade-data.sql`](sql/upgrade-data.sql) | 每次启动幂等执行 | 补齐旧库新增的示例机台，同样属于演示主数据维护。 |
| 14 天业务流水 | [`DemoDataInitializer`](backend/src/main/java/com/mesmax/boot/DemoDataInitializer.java) | `mes-max.demo-data.enabled=true`（默认开启）；仅当生产订单表为空时生成；固定随机种子 `20260921` | 生成 36 工单 / 210 工序任务 / 238 报工 / 228 序列号，以及停机、状态日志、遥测历史、检验、不合格品、SPC、追溯、刀具使用/刃磨/对刀、点检/保养/故障、安灯等演示流水。真实环境关闭：`--mes-max.demo-data.enabled=false`（或配置项设为 `false`）。 |
| 机台实时数据 | [`MachineSimulator`](backend/src/main/java/com/mesmax/board/MachineSimulator.java) | `mes-max.simulator.enabled=true`（默认开启），默认每 2 秒一轮 | 模拟主轴转速/负载、进给、坐标、程序号、状态机与报警，写入内存 `MachineStateRegistry`、经 SSE 推送、更新 `md_machine` 状态，并约每 30 秒写一条 `prod_machine_telemetry`。真实环境关闭：`--mes-max.simulator.enabled=false`，由真实设备网关适配替代。 |
| H2 数据库与控制台 | `h2` profile | 默认开启，仅本机访问 | 用于演示 / 开发；生产请用 `mysql` profile，H2 控制台不会装配。 |

**注意**：演示流水生成器与设备模拟器都是**进程内启动组件**，不是 HTTP 接口；它们只负责预填或模拟数据，不会改变业务接口的权限与状态机规则。

### 6.2 接入真实数据的步骤

1. **切换生产数据库与安全配置**
   - 使用 `--spring.profiles.active=mysql`（或 Docker Compose）；生产环境显式配置 `MES_JWT_SECRET`，修改默认账号口令并按需停用演示账号。
2. **关闭演示数据与模拟器**
   - 启动参数加入 `--mes-max.demo-data.enabled=false --mes-max.simulator.enabled=false`，或在配置中等价设置；两者都关闭后，空库不再生成演示工单，也不再产生模拟机台实时态。
3. **导入真实主数据**
   - 通过制造主数据接口（`/md/**`，需要 `masterdata` 权限）维护车间、工作中心、机床、物料/BOM、工序、工艺路线、客户、员工、班次；刀具台账与设备维保基础数据通过 `/tool/**`、`/equipment/**` 维护；毛坯批次台账 `trace_material_batch` 当前只有查询接口，需通过 SQL / ETL 导入。
   - 当前 `SqlBootstrap` 在空库时会自动执行 `seed-data.sql`；生产可先完成初始化后通过 `/md/**` 或 SQL 替换为真实主数据（并处理默认账号），或预先按 `schema.sql` 建库并准备正式用户/角色。**不要把演示机床、演示 BOM 与默认账号直接当作真实生产数据使用。**
4. **录入真实业务数据**
   - 计划员通过 `/order/**` 建单/下达/展开，`/schedule/auto` 或 `/schedule/assign` 排产，`/dispatch/**` 派工；车间通过 `/terminal/start|report|finish|stop|andon` 开工报工；质检通过 `/qc/**` 建单、录入实测值并判定；刀具/设备/安灯使用对应业务接口。
   - 报工记录会自动生成工序任务汇总、订单完工数量、序列号与 `trace_log`、OEE 与报表数据，**不要绕过业务接口直接改 `prod_task_report` / `prod_order_step` 等汇总表**（历史数据迁移需自行保证数量、状态与追溯关系一致）。
5. **接入真实设备数据（机台实时与遥测）**
   - 当前仓库**不内置** FOCAS2 / OPC UA / MTConnect / MQTT 驱动，也没有通用的遥测 HTTP 写入端点。真实产线需要实现一个采集网关适配层（Java 组件或独立网关服务），把 CNC/PLC 数据写入以下位置：
     - **实时态（2 秒级）**：更新 `MachineStateRegistry` 中对应机台的 `LiveState`（状态、当前工单/工序/程序号、转速、进给、负载、坐标、刀号、报警、计数），并通过 `SseService.publish("machines", ...)` 推送看板。
     - **状态履历**：状态跃迁时调用 `ProductionService.writeStatusLog(...)`（写 `prod_machine_status_log` 并同步 `md_machine.status/run_state`），或等价地按相同字段落库。
     - **历史遥测**：按采集周期写入 `prod_machine_telemetry`（字段：`machine_id`、`ts`、`spindle_speed`、`feed_rate`、`feed_override`、`spindle_load`、`axis_x/y/z`、`program_no`、`tool_no`、`alarm_code`、`run_state`、`part_count`、`power_kw`、`coolant_on`）。
   - **不要同时开启 `MachineSimulator` 与真实网关**：模拟器会覆盖 `MachineStateRegistry` / `md_machine` 状态与 SSE 推送。网关接入后应设置 `mes-max.simulator.enabled=false`。
   - 现有 `POST /terminal/machineState` 只是**人工状态切换**（写状态日志与机台主数据），不能替代完整遥测/实时态采集；若外部网关通过 HTTP 推送，需要在后端新增受鉴权的采集写入接口（见 6.3 与 [接口文档](docs/05-接口文档.md)）。

### 6.3 接口分类：哪些是真实数据接口

| 类别 | 接口 / 组件 | 当前状态与说明 |
|---|---|---|
| 真实主数据写入 | `/md/**`、`/md/bom/item/save`、`/md/routing/step/save`；`/tool/**` 的 CRUD 与装刀/卸刀/刃磨/对刀；`/equipment/**` 的点检、保养、故障；`/system/**` 用户/角色/字典；`/auth/**` | **已实现**，可直接承载真实业务数据；写操作按模块权限校验，操作日志留痕。 |
| 真实生产业务写入 | `/order/save`、`/order/release/{id}`、`/order/expand/{id}`、`/order/status/{id}`；`/schedule/auto`、`/schedule/assign`；`/dispatch/create`、`/dispatch/batch`、`/dispatch/receive/{id}`；`/terminal/start`、`/terminal/report`、`/terminal/finish`、`/terminal/stop`、`/terminal/andon`、`/terminal/machineState`；`/stop/save`、`/stop/close/{id}`；`/andon/respond/escalate/resolve` | **已实现**，是现场业务数据的事实入口；报工会联动工序/订单、序列号追溯、OEE、停机与安灯。 |
| 真实质量数据写入 | `/qc/item/save`、`/qc/firstArticle/{stepId}`、`/qc/judge/{id}`、`/qc/delete/**`；`/defect/handle/{id}` 及通用 CRUD；`/spc/save`、`/spc/update`（通用 CRUD）与 `/spc/analyze` | **已实现**；检验项自动判定、终检门禁、不合格品闭环与 SPC 分析均基于真实录入数据。 |
| 只读查询与统计 | `/board/**`、`/machine/live`、`/machine/{id}/**`、`/order/**`、`/schedule/gantt|machineLoad|pending`、`/dispatch/page`、`/report-task/**`、`/qc/**` 查询、`/tool/overview|usage|trace`、`/equipment/**` 查询、`/trace/**`、`/stats/**` | **已实现只读**；当底层业务表是真实数据时返回真实结果。`/board/**` 与 `/machine/live` 的机台实时部分依赖 `MachineStateRegistry`（演示时由模拟器填充）。 |
| 设备数据采集（理论上真实接入点） | `MachineStateRegistry`、`SseService`、`prod_machine_telemetry`、`prod_machine_status_log`、`md_machine`；建议外部网关使用的理论 HTTP 采集接口（如 `POST /machine/telemetry/batch`、`POST /machine/state`） | **适配层与 HTTP 采集接口当前未内置**：仓库内只有 `MachineSimulator` 演示实现；真实接入需按 6.2 第 5 步实现网关适配并关闭模拟器。`prod_machine_telemetry` / `SseService` / `MachineStateRegistry` 已是现成的落库与推送通道。 |
| 演示 / 模拟专属 | `DemoDataInitializer`、`MachineSimulator`、H2 控制台 | 仅用于演示与回归；通过 `--mes-max.demo-data.enabled=false`、`--mes-max.simulator.enabled=false` 与 `mysql` profile 关闭/替换。 |

> 更详细的数据库字段、部署参数与接口请求/响应，见 [技术架构与数据库设计](docs/03-技术架构与数据库设计.md)、[部署运行手册](docs/06-部署运行手册.md)、[接口文档](docs/05-接口文档.md)，以及 [`sql/README.md`](sql/README.md)。

## 七、文档索引

1. [GitHub 同类系统调研报告](docs/01-GitHub同类系统调研报告.md) —— 调研了 10+ 个开源 MES 项目，提炼可复用经验
2. [需求规格与功能架构](docs/02-需求规格与功能架构.md)
3. [技术架构与数据库设计](docs/03-技术架构与数据库设计.md)
4. [工业化 UI 设计规范](docs/04-工业化UI设计规范.md)
5. [接口文档](docs/05-接口文档.md) —— 227 条后端路由
6. [部署运行手册](docs/06-部署运行手册.md)
7. [测试与验收报告](docs/07-测试与验收报告.md) —— 交付前实际执行过的验证记录

## 八、交付前验证摘要

| 验证项 | 结果 |
|---|---|
| 后端编译（`mvn clean compile`） | ✅ 通过 |
| 后端单元测试（`mvn clean package`） | ✅ 70/70 通过（JWT / OEE 口径 / 口令哈希 / 种子口令守卫 / 工业回归） |
| 后端启动 + 自动建表 + 灌种子 + 生成 14 天演示流水 | ✅ 通过（36 工单 / 210 工序任务 / 238 报工 / 228 序列号） |
| 二次启动幂等（不重复灌种子） | ✅ 通过 |
| 核心接口冒烟测试 | ✅ 62/62 通过（含权限、空请求体、写操作链路） |
| 定向回归（数据正确性 / 安全 / 分页 / 口令） | ✅ 21/21 通过 |
| 安全与一致性加固回归（状态机 / 追溯 / SPC / 读写权限 / 节流） | ✅ 32/32 通过 |
| 越权访问拦截（现场数据读放行、账号与日志读拒绝、写拒绝） | ✅ 通过（403） |
| 写操作留痕（操作日志） | ✅ 通过 |
| 前端 53 个文件 SFC 编译 + 42 个模板作用域检查 | ✅ 通过 |
| 前后端接口一致性（后端 227 条路由 / 前端 111 个调用） | ✅ 通过 |
| 种子数据行列一致性（229 行） | ✅ 通过 |
| 前端生产构建 `npm run build` | ✅ 通过（`frontend/dist`，gzip 后 echarts 包 343 KB） |

**上述结论都可以复跑**：验证脚本在 [`tools/`](tools/README.md)（12 个脚本，无需 `npm install`），
每条结论都能对应到具体命令与原始输出：

```bash
node tools/smoke-api.mjs          # 62 项接口冒烟
node tools/verify-fixes.mjs       # 21 项定向回归
node tools/verify-hardening.mjs   # 32 项安全与数据一致性加固回归
node tools/verify-sse.mjs         # SSE 推送节奏
cd backend && mvn clean package   # 70 项单元测试并打包
```

四轮独立复审累计修复的主要问题（每条都有验证输出，详见
[测试与验收报告](docs/07-测试与验收报告.md) 的附录）：
报工数量翻倍、单机 OEE 假数与双接口口径不一致、订单完成率虚高、SPC 取最旧样本、
未知角色放行、JWT 默认密钥与无 `exp` 令牌、URL 编码绕过权限、分页越界、
SSE 同步阻塞采集循环、**Docker 构建上下文越界**、**口令明文全链路**、
403 分支 ThreadLocal 泄漏、H2 暴露面、MySQL 索引静默丢失、`PUT /update` 绕过更新钩子；
第四轮：**已完工工序可重复开工报工**、**序列号追溯只写前 5 件且重复计数**、
**SPC 无公差时编造 Cp/CpK=1**、账号与操作日志被只读角色越权读取、CORS 通配任意来源、
查询串令牌进入外部日志、异常消息回吐内部类名、登录无失败节流、采集循环 N+1 查询、
MTBF 把在跑的一段记成 0、统计区间缺上界。

近期围绕「工业可用」补做的并发与一致性加固：**同机开工互斥**、**跨机台完工汇总**、
**取消工单与开工锁序**、**终检 PASS 才放行**、**检验录入/判定统一「工单 → 检验单」行锁**、
**完工后检验记录锁定**、**通用保存/更新禁止改写判定结论与检验归属**、
**检验项增删改自动回退 PENDING**、**删除检验单同步清理明细**、
**设备故障/保养并发幂等**、**批量派工过滤已有任务**、**自定义单号对账**、
**旧库升级幂等补齐新增机台**、**新工单自动生成序列号并按全工序记录判定完工**、
**排产调整同步派工单**、**自动排产排除挂起单并阻断前道缺机台的后道工序**、
**报工数量/时长校验与提前完工拦截**、**订单列表补齐工序进度**、
**不良数量按抽样件数口径统计**、**停机反向时间校验**、**不可用机台禁止派工**、
**自动排产同步派工单并避让机台既有负荷与在制前道**、**派工单计划量边界校验**、
**小数报工累计追溯**、**追溯待检不算合格**、**停机局部更新/关闭时间校验**、
**分批派工报满自动关闭并支持补派剩余数量**、**小数累计完工判定浮点容差**、
**自动排产保留被阻断后道的机台负荷并串行化并发请求**、**终检单绑定序列号并同步追溯质检结果**、
**分批提前终检不重开已报满派工单**、**终检退回待判定同步回退追溯**、
**多序列终检全部通过后统一同步**、**批量派工支持分批剩余工序且终端按派工单统计已报量**、
**终端待处理任务不受历史派工单挤占**、**补报新终检单重置序列号追溯结论**、
**删除已判定终检单后按剩余检验单回退追溯结论**、**终端 RUNNING 任务优先保留不被队列挤占**、
**终端当日产量与完工列表按全天统计**、**删除最后一张待判定终检单后剩余 PASS 立即放行**、**检验中工序禁止删除唯一终检单**。

## 九、发现问题，就改问题

**这个仓库欢迎所有人提出问题、动手改问题。** 你不必是 CNC 行业的人，也不必先把整个仓库读完。

- **发现任何问题 → 开 [Issue](https://github.com/Zylcyl/mes-max/issues/new/choose)。**
  跑不通、算不对、看不懂，都算问题。**看不懂本身就是问题**（说明文档没写清）。
  提 Issue 不需要你会写代码，只描述现象也完全可以。
- **想动手改 → 直接提 [Pull Request](https://github.com/Zylcyl/mes-max/pulls)。**
  分支命名、自检清单、代码约定见 [贡献指南](CONTRIBUTING.md)。
  错别字和文档修正不用先开 Issue，直接 PR 更快；动数据库结构或接口契约请先开 Issue 对齐方向。
- **不会因为「改得小」而轻视任何贡献** —— 一行文档修正和一次架构重构同样有价值。

> 项目里每一轮修复都留了**可复跑的回归脚本**（见 [`tools/`](tools/README.md)）。
> 希望你修完问题时，也补一条能复现它的断言，把这个习惯保持下去。

## 十、开源协议

本项目采用 [MIT 协议](LICENSE)，可自由使用、修改、分发与商用，保留版权声明即可。

Copyright (c) 2026 Zylcyl
