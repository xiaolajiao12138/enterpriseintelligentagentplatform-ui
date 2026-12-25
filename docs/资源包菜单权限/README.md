# 资源包菜单权限

范围：在资源包增加左侧栏菜单资源，多选并分配给个人或组织；管理员全部菜单，其他用户按有效包授权显示。菜单控制侧栏显示，功能资源操作仍使用原有权限。

## 当前规则（2026-11-05）

资源已删除时，资源包保留历史关联及名称，显示“已清理”，有效资源计数和新增分配自动排除这些成员。管理员及普通合法分配员均按剩余有效成员的权限交集操作；页面缺少某资源或账号无权查看不等于资源已删除，仍按有效成员限制分配。

单条、批量资源包分配、角色转授和 Key 绑定共用后端有效成员规则。只剩菜单时仅可用 `USE`
授予菜单访问；既无有效资源也无菜单时提示“资源包暂无有效内容”，不新增分配。有效资源仍依赖已删除 Skill
等资源时，明确返回依赖失效错误，不自动修改发布绑定。

本次不批量更新业务数据、不改变历史发布版本，没有新增
DDL、依赖和配置；须部署新代码后生效。字段及错误码见[接口契约](../API.md#12-资源包已清理成员与有效转授)
，实际验证与限制见[变更记录](../CHANGELOG.md)。可复跑的隔离入口：

```sh
bash scripts/verification/resource_bundles/verify-deleted-member-transfer.sh
bash scripts/verification/resource_bundles/verify-sql.sh
PLAYWRIGHT_MODULE=/absolute/path/to/playwright node scripts/verification/resource_bundles/verify-browser.mjs
```

Java 探针需要 JDK 21 和已构建后端 JAR，以内存 Mapper 验证真实服务；SQL 入口仅使用本机已缓存 PostgreSQL 9.2.4
镜像和任务自有无网络容器，结束清理；浏览器使用已构建前端及合成 API、自有随机端口，结束关闭。证据路径分别可通过
`BUNDLE_VERIFY_EVIDENCE_DIR`、`BUNDLE_SQL_EVIDENCE_DIR`、`BUNDLE_BROWSER_EVIDENCE_DIR` 指定。不连接既有业务库、用户中心或收费模型。

## 历史菜单改造材料

- [设计与计划](02-实施计划.md)
- [增量DDL入口](03-数据库DDL.sql)
- [验证记录](06-验证记录.md)
- [交付说明](07-最终交付说明.md)

原菜单改造源码基线 `evidence/menu-permissions/source-before/`；历史验收证据 `evidence/menu-permissions/`
。当时无新增环境配置、依赖、服务和端口；这些记录不替代当前代码验证。
