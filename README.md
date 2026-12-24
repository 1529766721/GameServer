# GameServer · 岸线行动

基于 Java 21、Netty、Spring Boot 的 5V5 射击游戏。浏览器和 TCP 客户端接入同一套服务端权威战斗逻辑。战斗每秒推进 30 次，常规二进制快照每秒广播 15 次，兼容旧版 JSON 客户端。

## Kubernetes 部署

在仓库内运行以下命令。将镜像地址和上下文替换为自己的配置。需要 Python 3.9+、已登录镜像仓库的 Docker、kubectl、可用的集群和默认存储类。

```sh
python3 deploy/cluster.py --context my-cluster --image registry.example.com/team/arena:v1 --publish --apply
kubectl --context my-cluster -n arena port-forward service/arena-edge 8080:8080 9090:9090
```

打开 [游戏页面](http://127.0.0.1:8080/)。已有镜像可以省略 `--publish`。仅生成清单可同时省略 `--apply` 和 `--publish`，此时不会创建密码或连接集群。默认部署两个网关、两个区服和一个带持久卷的 MySQL 8.4。内置数据库适合小规模起步。详见 [部署与维护](docs/06-cluster.md)。

## 多区服架构

网关按标准化账号做 Jump Consistent Hash 分区，同一套区服列表下重连会回到原区。每个区服独立匹配，大厅将新房间交给已分配房间数最少的分片。房间状态由所属分片串行更新。所有区服共享账号、积分和历史对局。区服以稳定 ID 找回已持久化的待结算记录。

## 玩家输入如何进入战斗

每名玩家独立保留最近 10 条输入，满员 5v5 房间每帧最多读取 100 条。分片线程按玩家合并输入，移动和瞄准取最新值，开火和换弹各保留一次触发。超额输入覆盖自己的旧状态，不占其他玩家的名额。详见 [架构与线程](docs/01-architecture.md)。

## 第一次上手

从源码构建使用 JDK 21 和 Maven 3.9，在有根 pom.xml 的目录执行。

```sh
mvn clean package -DskipTests
java -jar server/target/server-1.0.jar
```

IDEA 中打开根 pom.xml，Project SDK 与 Maven Runner 都选 JDK 21。导入依赖后运行 `arena.Application.main`。控制台显示 Arena 地址后再打开页面。默认 H2 文件位于启动工作目录的 data 下，切换工作目录会使用另一份账号库。

1. 访问 [http://127.0.0.1:8080/](http://127.0.0.1:8080/)。用 3 至 16 位字母、数字、下划线和至少 8 位的**专用测试密码**注册。账号转为小写。注册后自动登录。
2. 点击“开始匹配”。先到先排，满 10 人立即开局，默认等 6 秒后用机器人补空位。两人练习请先在两个窗口登录不同账号，再连续匹配。
3. 用 WASD 移动，指向鼠标瞄准，按住左键射击，R 换弹。白环和 YOU 标的是自己。青色与橙色代表两队。每发 25 点伤害，友军免伤，12 发弹匣，空仓自动换弹，死亡后 5 秒复活。
4. 每局 5 分钟，击杀数高者胜。同账号在另一个窗口登录会接管旧连接。局内断网会尝试重连，刷新页面后需重新登录。离线角色留在原地，仍可受伤，直到本局结束。
5. 结算先显示“结算中”，事务成功后显示“已入账”。打开“战绩与排行”查看前十名与自己的最近五局。每局积分为 10 + 5 × 击杀数 + 胜方奖励 20。
6. 终端用 Ctrl+C 停服。停止会结束尚未完成的房间。不要同时运行 IDEA 进程和打包的 JAR。

## 配置

| 环境变量 | 默认值 | 用途 |
|---|---|---|
| BIND | 127.0.0.1 | 两个监听端口共用，仅本机 |
| WEB_PORT / TCP_PORT | 8080 / 9090 | HTTP 与 WebSocket / 二进制 TCP |
| GAME_SECONDS | 300 | 1 至 3600 秒，初学建议设 25 |
| MATCH_WAIT_MS | 6000 | 队首等待上限，约每 100ms 检查一次 |
| SHARDS | 2 | 房间逻辑线程数，正整数 |
| DB_URL | jdbc:h2:./data/arena;MODE=MySQL | JDBC 地址 |
| DB_USER / DB_PASSWORD | sa / 空 | 默认仅嵌入式 H2 使用 |
| REDIS_HOST | 空 | 留空直接查 SQL，设置后使用 6379 端口缓存前十名 |

临时缩短一局，macOS / Linux 使用 `GAME_SECONDS=25 java -jar server/target/server-1.0.jar`。Windows PowerShell 先执行 `$env:GAME_SECONDS="25"`，再运行上面的 Java 命令。

## Docker Compose

需要 Docker 和 Compose v2。在根目录创建不提交的 .env，写入一行 `DB_PASSWORD=替换为你生成的随机测试密码`。然后执行以下命令。

```sh
docker compose up --build -d
docker compose logs -f arena
docker compose down
```

MySQL 8.4 保存账号、积分与战绩，Redis 7 缓存排行榜。数据库不映射到宿主机，网页和 TCP 仅映射到宿主机回环地址。Compose 首次初始化后密码保存在 MySQL 数据卷，修改 .env 不会自动改数据库用户密码。停止后数据卷仍保留。

需要本地多区服时，使用同一份 .env 执行 `docker compose -p arena-lab -f compose.cluster.yaml up --build -d`，浏览器访问 [网关](http://127.0.0.1:18080/)。这套配置使用独立的数据卷。

## 学习顺序

| 阅读 | 在代码中验证 |
|---|---|
| [01 · 架构与线程](docs/01-architecture.md) | 追踪一次匹配和一条输入，理解线程归属、排队与重连 |
| [02 · 协议与客户端](docs/02-protocol.md) | 拆解 TCP 包头、Protobuf、WebSocket 和快照 |
| [03 · 战斗与存储](docs/03-battle.md) | 推演 30 Hz 战斗，复现事务回滚和重复发奖保护 |
| [05 · 电话面试](docs/05-interview.md) | 从 Java Web 经历过渡到游戏服务器，逐题练习 |

## 适用范围

HTTP、WebSocket、TCP 默认明文，仅使用测试账号，不要直接用于公网。分区内匹配，暂不支持跨区组队、运行中无损迁房、断电恢复对局、客户端移动预测或历史回滚判定。实际容量取决于服务器配置、网络、存储与房间负载。
