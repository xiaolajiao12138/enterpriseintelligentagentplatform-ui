# agent_platform 云端缺表迁移

来源：`127.0.0.1:5432/agent_platform`，PostgreSQL 9.2.23。
目标：`146.235.216.231:5432/agent_platform`，PostgreSQL 16.3。
模式：`agent_platform`。用户确认只补表结构。

迁移前：本机 61 张表、48 个序列；云端 51 张表、39 个序列。

| 云端缺失的表 | 字段数 |
|---|---:|
| `agent_news_article` | 22 |
| `agent_news_summary` | 22 |
| `agent_project_news_brief` | 19 |
| `crm_customer` | 25 |
| `crm_customer_bid_record` | 18 |
| `crm_customer_contact` | 13 |
| `crm_customer_financial` | 20 |
| `crm_customer_litigation` | 18 |
| `crm_customer_profile` | 25 |
| `crm_customer_relation` | 21 |

增量 SQL：`missing-tables.sql`，包含 10 张表、9 个序列、10 个主键、18 个其他索引、6 个外键及字段/表注释；CHECK 约束位于 CREATE TABLE 内。
9 个序列均属于本次新增表；6 个外键均引用本次新增的 crm_customer 表。
PostgreSQL 16 已移除 default_with_oids 设置，增量 SQL 仅移除该设置，并将 statement_timeout 从 0 调整为 30 秒。

已有表的列名集合没有缺失列；47 张共有表存在类型、默认值或跨版本表达式文本差异，详细原始结构保存在 local-preflight.json / cloud-preflight.json，本次保持云端已有定义。
本机 3 张新闻表的初始合计行数为 2,275，CRM 7 张表为空；本次不导入这些数据。

执行器：`/usr/bin/python3 -B apply_missing_tables.py --apply`。默认不带 --apply 时仅进行离线检查。
执行方式：在单一事务内创建、核对新增对象和既有定义，再提交；提交后使用新连接再次核对。

执行状态：已提交，执行器退出码 0；独立审查问题已修复，复核无剩余实质问题。

执行后云端共有 **61 张表、48 个序列、233 个索引**。新增 10 张表、9 个序列、203 个字段、31 个约束、28 个索引；提交前新表行数均为 0。已有 51 张表及原有序列、索引、约束等定义与执行前快照一致。

新增结构在事务内及提交后的新连接中各复核一次；PostgreSQL 9.2/16 的 CHECK 文本转换差异按字面量等价转换进行比对。

执行目录：`/Users/star/深能集团项目/code/Backend_Standard_Platform_AgentPlatform/newplatform`。

完整命令：

```bash
/usr/bin/python3 -B -u db/cloud-agent-platform-20261027/apply_missing_tables.py --apply
```

退出码：`0`；成功标记：`CLOUD_AGENT_PLATFORM_MISSING_TABLES_MIGRATED`。详细结果为 `execution-result.json`，独立审查记录为 `review-result.json`。
