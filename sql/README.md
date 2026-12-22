# SQL 脚本说明

| 文件 | 用途 |
|---|---|
| `schema.sql` | 建表脚本，42 张表（41 张业务表 + `sys_sequence` 取号表）+ 索引。全部使用 `CREATE TABLE IF NOT EXISTS`，可重复执行 |
| `seed-data.sql` | **演示 / 示例主数据**种子：车间/工作中心/12 台示例机床、物料/BOM、工序/工艺路线、客户、员工、班次、刀具台账、点检项、保养计划、毛坯批次，以及 7 个默认演示账号 |
| `upgrade-data.sql` | 已有开发库的**幂等增量示例主数据**（补齐新版本新增机台等） |

## 哪些是演示数据

1. **`seed-data.sql` 是示例主数据，不是真实工厂主数据**：`SqlBootstrap` 会在 `sys_user` 为空的空库首次启动时自动执行它；
   当前没有单独的 seed 开关。真实部署请初始化后通过 `/md/**`、`/tool/**`、`/equipment/**` 接口或 SQL 替换为本厂主数据，
   并修改/停用默认演示账号（或在初始化前预置正式用户/角色让 seed 跳过）。
2. **业务流水由代码生成，不在 SQL 里**：`com.mesmax.boot.DemoDataInitializer`
   （配置 `mes-max.demo-data.enabled=true`，默认开启；固定种子 `20260921`）在订单表为空时生成
   14 天演示流水：订单、工序任务、派工、报工、停机、状态日志、遥测历史、检验、不合格品、SPC、
   序列号与追溯、刀具使用/刃磨/对刀、点检/故障/保养、安灯。真实环境请用
   `--mes-max.demo-data.enabled=false` 关闭。
3. **机台实时数据由 `MachineSimulator` 模拟**（`mes-max.simulator.enabled=true`，默认开启）：
   写内存实时态、SSE、`md_machine` 状态与 `prod_machine_telemetry`。真实设备需实现采集网关适配，
   并设置 `--mes-max.simulator.enabled=false`，详见 [技术架构与数据库设计](../docs/03-技术架构与数据库设计.md) 3.3 节。

## 两个脚本的分工

**为什么业务流水（订单、报工、停机、遥测、检验、追溯）不在这里？**

因为这些数据之间存在强一致性约束：

- 报工数量 → 汇总成工序任务的完工数量 → 再汇总成订单完工数量，三级必须对得上；
- 追溯记录必须引用**真实存在**的机床、NC 程序号、刀具编号与毛坯批次；
- 停机记录要能归因到当时正在加工的那张工单。

手写 SQL 几乎必然出现对不上的数据。因此这部分由后端
`com.mesmax.boot.DemoDataInitializer` 使用固定随机种子（`20260921`）确定性生成，
每次初始化得到完全相同的数据集，便于演示与回归测试。真实生产业务流水应通过
`/order/**`、`/schedule/**`、`/dispatch/**`、`/terminal/**`、`/qc/**` 等业务接口产生。

## 执行方式

正常启动后端时**不需要手工执行**：`SqlBootstrap` 会在启动时自动定位并执行这两个脚本
（建表始终执行，种子数据仅在空库时执行）。

手工执行（例如用 MySQL 客户端初始化生产库）：

```bash
mysql -uroot -p mes_max < schema.sql
mysql -uroot -p mes_max < seed-data.sql
```

## 需要重置演示数据时

```bash
cd backend
set MES_RESET=-Dmesmax.db.reset=true && run.cmd      # Windows
MES_RESET=-Dmesmax.db.reset=true ./run.sh             # Linux/macOS
```

程序启动时会执行 `DROP ALL OBJECTS` 清空库，然后重新建表并灌入种子 + 演示流水。
该操作仅用于演示 / 开发环境，**生产环境禁止执行**。
