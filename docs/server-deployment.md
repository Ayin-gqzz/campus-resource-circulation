# 服务器演示版部署

服务器入口在原桌面程序旁增加 HTTP 适配层，复用 `DemoService`、JDBC 仓储和数据库迁移脚本。添加 `--server` 启动网页演示，默认启动桌面版。网页包含闲置集市、想买／想卖、沟通与双方协商、库存、互评、个人页和消息提醒。

## 本地运行

### Swing 联网版

Windows 上双击 `启动校园循环.cmd`。在连接窗口可用已有个人账号登录，服务器地址可在「服务器设置」中修改。课堂演示请切换到「课堂演示」并输入访问码。两端登录同一种模式、使用相同身份后，能查看同一批服务端数据。网页与 Swing 各自持有登录会话。

运行 `启动校园循环.cmd --offline` 可使用独立的本地演示库。

安装 Java 17+，执行 `mvn clean verify`。在 PowerShell 中先设置至少 16 字符的演示访问码，再启动：

```powershell
$env:CAMPUS_DEMO_ACCESS_CODE = Read-Host '设置本次演示的访问码'
java -Dcampus.server.host=127.0.0.1 -Dcampus.server.port=8080 -Dcampus.demo.db=data/server-demo.db -jar target/campus-resource-circulation-0.1.0-SNAPSHOT.jar --server
```

浏览器打开 `http://127.0.0.1:8080`。选择「注册」可使用小组访问码创建个人账号，然后用用户名和密码登录。选择「课堂演示」可使用同一访问码进入预置样例。服务器默认只监听本机。需要局域网访问时显式设置 `campus.server.host=0.0.0.0`，使用分配给服务器的地址访问。`/healthz` 检查 HTTP 进程，`/readyz` 检查应用能否读取 SQLite 及操作收据表，两者均可直接查询。业务接口需要先登录。

课堂演示提供四个可切换的虚构身份。个人账号使用独立集市，个人会话由服务端绑定账号。两个集市各自显示本模式的在架物品，后端在提交意向时也会检查模式。注册固定为学生角色。数据库以独立随机盐和 PBKDF2-HMAC-SHA256 保存密码哈希。会话最多保持八小时，退出、停用账号或重启服务后需要重新登录。

默认在本机回环地址或 HTTPS 入口启用个人账号。如需在可信的校园网临时演示，可在服务环境变量中设置 `CAMPUS_ALLOW_HTTP_ACCOUNTS=true` 并重启服务，页面会提示使用专门为本项目设置的临时密码。正式 HTTPS 部署可将应用绑定在回环地址，使用受信证书的同机反向代理。代理须保留原始 `Host` 并覆盖 `X-Forwarded-Proto`，随后启用 `-Dcampus.accounts.trustLocalProxy=true`，使 HTTPS 会话 Cookie 带 `Secure` 属性。

## Linux 单机部署

推荐 Ubuntu 24.04 LTS，2 vCPU、4GB 内存、40GB 磁盘。Java 与数据库在同一台虚拟机，使用独立演示库。首次启动生成示例数据，后续启动自动升级并保留已有记录。

| 路径 | 用途 |
| --- | --- |
| `/opt/campus-circulation/app.jar` | Maven 构建的可执行包 |
| `/opt/campus-circulation/java/` | Linux x64 Java 17+ 运行环境 |
| `/etc/campus-circulation/demo.env` | `CAMPUS_DEMO_ACCESS_CODE=...`，仅 root 可读 |
| `/var/lib/campus-circulation/demo.db` | 由专用服务账号写入的数据库 |

使用仓库的 [systemd 服务配置](../deploy/campus-circulation.service)。先创建无登录权限的 `campusapp` 系统账号，将 JAR 和运行环境放到约定目录，配置访问码后执行：

```shell
sudo install -m 644 deploy/campus-circulation.service /etc/systemd/system/campus-circulation.service
sudo systemctl daemon-reload
sudo systemctl enable --now campus-circulation
sudo systemctl status campus-circulation --no-pager
curl -fsS http://127.0.0.1:8080/healthz
```

服务使用 384MB 最大 Java 堆，配置自动重启、专用账号与持久化目录。更新 JAR 后重启服务即可，不替换数据库。查看日志用 `journalctl -u campus-circulation`。数据库备份应停服后复制，或使用 SQLite 备份接口，避免复制未完成事务。

## 无业务网络时的安装

ESXi 的管理网络和虚拟机的业务网络相互独立。可以通过 vSphere API 和 VMware Tools Guest Operations，将校验后的 Linux Java 包和应用包传入虚拟机、安装 systemd 服务，并在虚拟机内部检查健康接口。此方式不要求虚拟机已获 IPv4，也不需要开启 ESXi SSH。

机内健康检查成功，代表程序已部署；浏览器从其他电脑访问，还需要为虚拟机配置由网络管理员分配的地址、路由与 DNS。不要凭猜测占用校园网静态地址。主机管理地址不是应用访问地址。

凭据、SSH 私钥、访问码及具体宿主机地址只保存在本机 `.env.*` 文件中，不写入本说明、不打入 JAR，也不提交 Git。上传应用使用新的服务器演示库，不复制本机使用中的个人数据库。

## 验证

`DemoHttpServerTest` 覆盖登录与退出、私有业务数据、同源写入校验、请求体大小限制、非法 JSON 和整数、跨参与者越权拦截、两件库存申请、带时间的留言、双方协商价格／校区／地点／时间、成交与互评，以及重开数据库后的发布记录。

浏览器验收另外检查桌面和 390px 手机宽度、发布表单、按物品分组的想买／想卖、完整交易操作与无横向溢出。

## 演示版完善

闲置集市采用桌面版的物品表格与详情布局。选择一行可查看描述、换物条件和库存明细。清除筛选会重置关键词、分类与校区，提醒里的「查看物品」直接定位到对应记录。发布人可为缺少地点的旧物品补填校区、地点与时间。发起意向后可在「想买」里留言和协商。沟通记录按时间显示留言、提案及处理结果，支持 Ctrl+Enter 发送。已过期的待处理交易需要双方重新协商时间。

「我的流转」在「想买」和「想卖」下分别提供「全部」「待我处理」「进行中」「已结束」筛选。待处理意向、待确认提案、已到交接时间和待评价会显示对应提示。已完成但待评价的交易同时出现在「待我处理」和「已结束」。个人页面可按物品打开收到的意向，窄屏可从详情回到选中的意向。消息提醒会显示当前库存状态，库存用完时仍能标为已读。

交接详情显示交易进度、当前金额、地点与北京时间。有新提案时，按单价、地点和时间对照显示变化。收件人可同意、拒绝或还价，发件人可撤回。还价会在同一笔数据库事务中关闭旧提案并发出新提案。待确认提案处理后才能确认预定或完成交接。如果确认期间约定发生变化，需要刷新后按新条件重新确认。

发布表单可在本机预览书籍封面，用文件名匹配五个预设样例并填入书名、科目和教材分类。封面识别预览留在本机。发布时可另选最多六张实物图片，也可在物品详情更新相册。顶部「刷新」用于主动重试连接。切换身份时暂时禁止其他操作，避免旧记录与新身份混用。

### 商品图片审核

网页发布商品和更新相册共用同一个审核入口。在保存前，服务端逐张交给本机的 [NudeNet 3.4.2](https://pypi.org/project/nudenet/3.4.2/) 320n 模型检查。模型对指定裸露类别给出不低于 0.70 的置信度时，网页提示更换对应图片，整批保留为未提交状态。审核服务不可用时可稍后重试，纯文字发布仍可使用。已有相册继续显示，下一次更换时检查新图片。此检测覆盖明显裸露，可能误判，商品分类、真伪和其他内容须另行判断。

在本地可用 Python 3.12 创建虚拟环境，安装 `deploy/photo-review-requirements.txt` 后运行 `python deploy/photo-review.py`。在 Ubuntu 上将程序和依赖清单放到 `/opt/campus-photo-review`，然后设置服务。

```shell
sudo python3 -m venv /opt/campus-photo-review/venv
sudo /opt/campus-photo-review/venv/bin/python -m pip install -r /opt/campus-photo-review/photo-review-requirements.txt
sudo install -m 644 deploy/campus-photo-review.service /etc/systemd/system/campus-photo-review.service
sudo systemctl daemon-reload
sudo systemctl enable --now campus-photo-review
curl -fsS http://127.0.0.1:18764/healthz
```

审核端只监听回环地址。依赖安装后，图片和模型推理均留在同机。审核端处理请求时不落盘保存图片。

语音输入可选用同机的 `campus-asr` 服务。该服务监听 `127.0.0.1:18763`，需要在 `/opt/campus-asr` 安装 [语音转写程序](../deploy/transcribe.py)、相应的 `sherpa-onnx` 和 NumPy 依赖，以及 SenseVoice 的 `model.int8.onnx` 和 `tokens.txt`。服务配置见 [campus-asr.service](../deploy/campus-asr.service)。服务不可用时，网页仍可手动填写文字。

登录限流只累计失败尝试，正常登录不会占用错误额度。错误时间和超出网页金额范围的输入返回明确的 400 提示，不作为服务器故障处理。

提供 [在线备份脚本](../deploy/backup.py)，使用 SQLite 原生备份接口生成一致快照，备份后执行完整性检查。安装到 `/opt/campus-circulation/backup.py` 后运行：

```shell
sudo python3 /opt/campus-circulation/backup.py
```

默认保存到 `/var/backups/campus-circulation/`，以 UTC 时间命名，备份文件仅拥有者可读写。更新应用前执行一次备份并保留原 JAR，替换后检查 `/healthz`、`/readyz` 与服务状态。恢复数据库时先停止服务，保留当前数据库副本，再选择确认过的备份。

## 写操作重试与版本升级

网页给发布、留言、预定等写操作生成请求编号。网络中断后，在同一页面原样重试会复用该编号。服务端在 24 小时内按请求编号识别已提交的操作。同一编号和相同内容返回原操作成功的结果，同一编号和不同内容返回 HTTP 409。业务写入与收据同时提交或同时回滚，重启后仍能识别有效收据。

版本 9 同时保存网页操作收据、物品相册和可选的楼栋编号。应用可直接升级网页版的版本 7、8 和地图分支的版本 7。更新前先保留旧程序和数据库快照，升级后检查 `/readyz`。回退旧程序时，先停止服务并保留当前数据库，再使用升级前的快照配合旧程序恢复。

网页版发布闲置时，展开「地图选楼栋（选填）」，切换校区，点击地图上的楼栋或从列表中选择。所选楼栋随物品保存，在集市详情中显示。交易双方另行填写约定交接的地点和时间。
