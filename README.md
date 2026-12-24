# GameServer · 岸线行动

Java 21 与 Netty 实现的 5V5 俯视角实时射击游戏。浏览器直接游玩，也提供走独立 TCP 协议的 Java 机器人。支持单进程和多区服部署，战斗由服务端统一判定。

## 二进制同步与并发验收

新版浏览器、TCP 机器人支持二进制快照，旧客户端继续使用 JSON。建议从 [07 · 协议、同机复测与集群验收](docs/07-scale-validation.md) 开始。运行 `python scripts/cluster_test.py --players 200 --seconds 60 --io 1` 可以复现本机双区服配置。集群目标为 10 万人，当前没有 10 万人真实在线通过记录。

## 多区服版本

本分支以 10 万玩家同时进行独立的 5V5 对局为扩容目标。已加入 Netty 网关、账号分区、批量匹配、持久化待结算记录与集群测试脚本。10 万在线尚未经过真实集群验收。部署参数、限制与实测见 [06 · 网关和多区服](docs/06-cluster.md)。

用 JDK 21 和 Maven 构建后，执行 `python scripts/cluster_test.py --players 100 --seconds 60`。本机自动启动一个网关、两个独立 H2 区服和一个压测 JVM。要共享账号和战绩，用 `compose.cluster.yaml` 启动 MySQL 版本。

## 玩家输入如何进入战斗

每名玩家独立保留最近 10 条输入，满员 5v5 房间每帧最多读取 100 条。分片线程按玩家合并输入，移动和瞄准取最新值，开火和换弹各保留一次触发。超额输入覆盖自己的旧状态，不占其他玩家的名额。详见 [架构与线程](docs/01-architecture.md)。

## 第一次上手

本压缩包提供源码，未附带预构建的 JAR。从源码构建使用 JDK 21 和 Maven 3.9，在有根 pom.xml 的目录执行。

```sh
mvn clean package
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

## 学习顺序

| 阅读 | 在代码中验证 |
|---|---|
| [01 · 架构与线程](docs/01-architecture.md) | 追踪一次匹配和一条输入，理解线程归属、排队与重连 |
| [02 · 协议与客户端](docs/02-protocol.md) | 拆解 TCP 包头、Protobuf、WebSocket 和快照 |
| [03 · 战斗与存储](docs/03-battle.md) | 推演 30 Hz 战斗，复现事务回滚和重复发奖保护 |
| [04 · 测试与性能](docs/04-testing.md) | 运行 JUnit、浏览器验收、压测机器人、AOI 对照实验 |
| [05 · 电话面试](docs/05-interview.md) | 从 Java Web 经历过渡到游戏服务器，逐题练习 |

## 适用范围

这是本机教学项目。HTTP、WebSocket、TCP 默认明文，仅使用测试账号，不要直接用于公网。分区内匹配，暂不支持跨区组队、运行中无损迁房、断电恢复对局、客户端移动预测或历史回滚判定。不要把本机连接测试写成生产承载量。
