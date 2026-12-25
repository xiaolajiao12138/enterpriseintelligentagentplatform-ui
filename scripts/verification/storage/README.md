# 文件存储验收与配置

执行目录为`newplatform`，仅操作`runtime/storage-*`、`.cache/storage-*`、本目录、`evidence/acceptance/storage`及已授权的隔离数据库。没有Java测试类，也不启停18080主应用或已有数据库/Qdrant容器。

生产默认`platform.files.backend=local`，持久文件保持`runtime/files/<fileId>`布局。切换为`s3`时配置如下（YAML由平台配置负责人维护）：

```yaml
platform:
  files:
    backend: s3
    s3:
      endpoint: https://s3.example.com
      region: us-east-1
      bucket: your-existing-bucket
      prefix: newplatform/
      path-style: true
      access-key-credential-ref: FILE:storage.s3.access
      secret-key-credential-ref: FILE:storage.s3.secret
```

endpoint为空时使用AWS SDK按region选择的标准地址；bucket由部署方准备。凭证通过`SecretService`的`FILE:`或`ENV:`引用解析。不要把真实密钥写进配置、命令参数、元数据或证据。新文件记录保存backend、endpoint、region、bucket、对象key、pathStyle及credentialRef，公开文件API不会回显这些字段。历史记录不受默认后端、bucket或prefix改变影响；没有storage字段的旧记录仍读取local。

写入前保存`file-write-job`冻结位置，写入后通过真实字节大小和SHA256校验再发布元数据；ETag不参与内容真实性判断。未完成或失败任务在下次启动按原引用核验，只有完整内容才补全file元数据。失败不会返回artifact.ready或伪成功文件；对象丢失、依赖失败和摘要不匹配分别保留真实错误。

`openReadable(actor,id)`和`openSource(id)`返回`MaterializedFile`。解析/OCR用try-with-resources，HTTP下载用`Mono.usingWhen`覆盖完成、错误、取消及获取中取消；临时副本不作为持久缓存。Run工作目录始终本地。单runtime目录只运行一个应用进程；启动时仅回收`file-materializations/s3-*.read`普通文件，拒绝目录符号链接且不跟随文件链接。多副本须分别使用独立本地runtime，本次不宣称共享临时目录多实例安全。

真实S3服务准备：

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/storage/prepare_s3.py
```

该命令从SeaweedFS官方GitHub release资产API下载4.48的`linux_arm64.tar.gz`，检查官方摘要、提取weed并用已有`ubuntu:24.04`运行。独立容器名`newplatform-storage-s3`，仅绑定`127.0.0.1:19130`。随机凭证仅存本任务0600文件。命令不会覆盖已有同名容器。`prepare_minio.py`保留此前MinIO官方仓库下载尝试的可重现路径；当前MinIO下载地址返回410、quay manifest匿名鉴权返回401，实际验收使用真实SeaweedFS，未使用协议fixture。

主代理完成构建并创建`newplatform_s3_acceptance`数据库后执行：

```sh
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/storage/verify_direct.py
PYTHONDONTWRITEBYTECODE=1 /usr/bin/python3 scripts/verification/storage/acceptance.py
PYTHONPYCACHEPREFIX=.cache/storage-pycache /usr/bin/python3 -m py_compile scripts/verification/storage/common.py scripts/verification/storage/start_app.py scripts/verification/storage/acceptance.py scripts/verification/storage/prepare_s3.py scripts/verification/storage/prepare_minio.py scripts/verification/storage/verify_direct.py
```

`verify_direct.py`隔离编译当前存储源码到`.cache/storage-compile`，真实SDK验证S3、本地工作目录、读取副本、SHA256、旧JSON与安全回收；同时检查JShell退出码、9个PASS、唯一RESULT及诊断，不把JShell进程0视为成功。

`acceptance.py`只用独立19131实例和隔离数据库，先local后S3再切回local，真实HTTP验证历史读取、S3字节、用户隔离、预览、Range、客户端提前关闭、损坏及丢对象、真实远端拒绝写入、失败任务和重启恢复。使用本轮UUID合成STAGED投影模拟对象写成而DB未写的崩溃窗口；用精确临时文件seed模拟硬退出残留，再实际重启进程。此边界不等于真实kill -9或真实数据库故障注入。应用凭证只在进程环境中从`runtime/config/local.env`读取，不写入报告；不调用18080主应用。报告记录完整命令、退出码、JAR及源码SHA256。

本轮环境问题保留在失败报告中：`common.http`覆盖Python的`http`模块名已改为直接导入CookieJar；本地化JShell反馈模式使用显式英文JVM locale；19131探测socket启用SO_REUSEADDR避免TIME_WAIT误判；SeaweedFS默认8卷被按bucket分配的volume占满，专用实例提高`-volume.max=64`并保留数据；S3实例启动后必须通过真实签名写读探针，容器Up不能替代ready。SeaweedFS支持PUT隐式创建bucket，远端失败用例使用未被服务授权的access凭证引用触发403，不人为改生产代码强制bucket检查。
