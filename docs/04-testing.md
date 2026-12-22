# 04 · 验收、性能与排错

## 可重复的验证

根目录运行 `mvn test`。单测使用临时 H2，NetworkTest 绑定系统分配的两个本机端口。测试不需要已启动的应用。运行 `mvn clean package` 会重新编译并生成可执行 JAR。

| 测试类 | 检查内容 | 数量 |
|---|---|---:|
| BattleTest | 斜向速度、重复输入、停止、墙体、冷却、换弹、击杀、复活、局时、机器人排除 | 5 |
| GridTest | 九宫格结果与全扫描一致，含负坐标 | 1 |
| WireTest | 半包和粘包组合、超长帧拒绝 | 2 |
| StoreTest | 登录、重复注册、错误密码、事务回滚和幂等 | 1 |
| RoomInputsTest | 同帧合并、连接替换与断开、独立额度、并发突发、溢出与重置 | 5 |
| ShardLoadTest | 负载窗口、同负载分配、扩容边界、CPU 和分片上限 | 3 |
| NetworkTest | 真实 TCP 注册、匹配、首帧、增量、终局、入账 | 1 |

### 双浏览器和同账号重连

在独立测试库上启动。下列命令适用于 macOS / Linux。在 PowerShell 里先用 `$env:GAME_SECONDS="25"` 与 `$env:MATCH_WAIT_MS="4000"` 设置变量，再运行 JAR。测试会创建随机账号。

```sh
GAME_SECONDS=25 MATCH_WAIT_MS=4000 java -jar server/target/server-1.0.jar
```

第二个终端执行以下命令。Python 仅用于自动操控浏览器，手动玩游戏不需要它。

```sh
python -m pip install playwright
python -m playwright install chromium
python scripts/browser_smoke.py
```

脚本在同一局验证两名真人、按键移动、开火扣弹、第三个窗口顶号接管、旧连接退出、结算和历史查询。如使用已有 Chromium，可设置 CHROME_PATH 为可执行文件绝对路径。运行时不要加其他客户端抢占测试队列。

### TCP 机器人

保持默认 5 分钟对局启动，另开终端。下面启动 10 个连接，每个进入战斗后运行 5 秒。机器人仅连接本机，使用独立随机测试账号，读取快照后发送输入。每次运行都会写入账号，离线后房间持续到正常结束。

```sh
java -jar server/target/server-1.0.jar robot 10 5
curl http://127.0.0.1:8080/metrics
```

joined 是进入对局的客户端数，frames 是全量和增量消息的接收总数，errors 是异常客户端数。sampledP99GapUs 每十次接收采一个客户端相邻快照间隔，单位微秒。它包含 15 Hz 发送节奏和调度延迟，不能按请求往返耗时解释。机器人分批启动，受密码计算和等待窗口影响，即使输入 10 个也未必在同一个房间。

### 九宫格对照

```sh
java -cp engine/target/classes arena.Grid
```

固定种子 42，在 4000 × 4000 的地图放 1000 个点，视距 400。全场广播得到 999000 个有向接收关系。Grid 用视距作为格边，查询当前格和邻近八格后按距离过滤，得到 28562 个关系。这个值描述一次静态分布下的接收对象数，不能直接等同于节省的带宽或 CPU。实际 5V5 使用全房间同步，Grid 作为独立实验，不影响玩法。

## 改用房间队列前的历史实测记录

Java 21，受限 Linux 开发环境，服务和客户端同机。Maven 打包成功，10 个测试通过。使用打包后的 JAR、内存 H2 和本机 Redis 6.2，SHARDS=2，局长 25 秒，匹配等待 4 秒。先运行浏览器验收，再使用同一个服务运行 TCP 短测。

- 两名浏览器玩家同房，旧连接被顶下线后，新连接在原房继续。结束后能查战绩，Redis 上 ZCARD arena:leaders 等于 2。
- 10 个 TCP 客户端各跑 5 秒，joined=10，frames=769，errors=0，sampledP99GapUs=105734。
- 累计 roomTicks=926，slowShards=9，maxShardMicros=108652，failedSettlements=0。采样时还有 1 个未结束的房间。指标涵盖两轮测试和启动预热。
- 环境未提供 Docker，未实跑 Compose 的 MySQL 8.4 + Redis 7 组合。H2 的兼容模式不能证明 MySQL 行为完全一致。

## 怎样排查慢帧

慢帧指一个分片更新其所有房间的耗时超过约 33.33ms。roomTicks 按房间计数，slowShards 按分片循环计数，两者不可直接相除求慢帧率。实际观测到的峰值约 109ms，不能据此推断原因。

1. 固定机器和局长，先让 JVM 预热，再记录压测前后指标差。将机器人与服务器的 CPU、GC、内存使用分开观察。
2. 使用完整 JDK 的 `jcmd -l` 找到服务 PID，执行 `jcmd PID JFR.start name=arena settings=profile duration=60s filename=arena.jfr`，把 PID 换成数字。
3. 在 JDK Mission Control 中查看 battle 线程的热点、对象分配和 GC 暂停。特别对比 Room.broadcast 的 JSON 序列化、Battle.frame 的对象分配和碰撞检测。
4. 固定一种变量做对照，例如关闭增量比较后发送全量、改变分片数量或改变机器人数量。至少多轮记录，避免将单次启动抖动归因于某段代码。

## 常见启动问题

- 找不到主类或 JAR 文件，先确认位于根 pom 所在目录，并使用 server/target 下带依赖的 .jar。
- 端口占用，停止另一份服务或修改 WEB_PORT、TCP_PORT。浏览器访问对应新地址，机器人进程也要读取相同 TCP_PORT。
- H2 文件锁，通常是两个进程共用数据目录。先正常关闭其中一个，不要删除数据库文件。
- 浏览器页面打开但没有连接，确认使用 HTTP 访问内置页面，避免直接双击 index.html。检查 /ws 握手以及 Host、Origin 是否对应。
- 三方容器不健康，先看 docker compose logs mysql redis，再看应用日志。确认数据库用户名、密码与已存在的数据卷一致。

另用默认文件型 H2 跑完一场缩短到 2 秒的对局，正常停服、重启后查到 1 行 battles 记录。这个检查验证战绩持久化，不代表能够恢复未结束房间。
