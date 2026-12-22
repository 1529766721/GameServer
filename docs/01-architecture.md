# 01 · 从 Spring MVC 到游戏服务器

## 先认识两个模块

`engine` 是纯 Java。Battle 只接受玩家输入、推进一个逻辑帧、导出不可变快照。测试可以在几毫秒计算游戏里的几秒钟。Grid 是独立的兴趣区域实验。

`server` 依赖 engine。Application 用 Spring Boot 创建和关闭 Store、Arena、Network 三个 Bean。Netty 接管监听端口、静态页面和消息处理。这里没有 Tomcat，也没有 Controller。按住 Ctrl 点击类名即可进入定义，Network 与 Application 在同一源文件内。

| Java Web 的经验 | 这里的对应位置 | 要注意的变化 |
|---|---|---|
| HTTP 请求映射 | Network.InputHandler 的 op 分发 | 同一连接上多次收发，不要求一问一答 |
| 当前用户 | Arena.Peer、online | Channel 断开后，英雄仍留在对局 |
| Service | Arena 和 Battle | 每个房间有人负责持续推进，即使没人按键 |
| DTO | Wire.Request、Battle.Input、Frame | 消息经过线程边界时只带可独立使用的数据 |
| DAO | Store | JDBC 是阻塞调用，单独调度 |
| 事务 | Store.settle | 发奖结果按整局提交 |

## 调试一次从登录到开火的流程

```mermaid
sequenceDiagram
    participant C as 浏览器
    participant N as Netty
    participant L as 大厅
    participant B as 房间线程
    participant D as 存储线程
    C->>N: login
    N->>D: 异步校验密码
    D->>L: 返回认证结果
    L-->>C: welcome
    C->>N: match
    N->>L: 加入有序等待队列
    L->>B: 路由玩家并交接房间
    B-->>C: start 和 frame
    C->>N: input
    N->>B: 向该房间的 RoomInputs 投递消息
    B->>B: 每帧按玩家合并输入，再推进一次战斗
    B-->>C: delta 或 frame
    B->>L: 对局结束，移除路由
    L-->>C: end
    L->>D: 提交不可变战绩
    D->>L: 事务完成
    L-->>C: saved
```

打开 IDEA，给下列位置加断点。断点属性选暂停当前线程，观察调试窗口的线程名。暂停太久会引发心跳超时，建议同时使用非暂停日志断点。

1. `Network.InputHandler.channelRead0`。一个连接有独立 Pipeline。EventLoop 可以照看多个连接。这里收到的 TCP 缓冲区由 SimpleChannelInboundHandler 自动释放，跨线程传递玩家名、连接身份和不可变的 Battle.Input，不传 ByteBuf。
2. `Arena.auth`。密码校验交给固定四个工作线程，等待队列容量 256。耗时工作结束后回到 lobby，才写 online。数据库繁忙时拒绝新任务并提示用户。
3. `Arena.command`。waiting 是 LinkedHashMap，重复点击匹配使用 putIfAbsent，不会把排队时间刷新。取消与成局谁先生效由大厅的执行顺序决定。
4. `Arena.match`。大厅按近期耗时选择 Shard，先登记 routes，再把房间交给对应的单线程调度器。双方按照进入顺序交替分队，当前没有按段位排序。
5. `Room.step`。观察线程名 battle-0、battle-1 等。每个分片可以持有多个房间，同一分片的房间依次执行。一个慢房间会影响同分片的其他房间。
6. `Battle.advance` 和 `Battle.hit`。网络线程不直接扣血。调试时看 Player 中的 hp、cooldown、ammo 如何变化，最后在 Room.broadcast 比较快照。

## 从 Channel 到玩家输入缓冲区

InputHandler 校验递增序号，再通过 Peer.inputs 投递。房间线程在 attach 时为每个玩家创建独立的 Slot。网络线程和房间线程在同一个 Slot 上同步，锁内只更新或取出输入，锁外调用 Battle.accept。每名玩家的本帧输入以取出时刻为界，随后到达的输入留到下一帧。

每人最多保留 10 条，10 名真人每帧最多读取 100 条，不能借用别人的额度。第 11 条覆盖最旧状态，并把被覆盖的开火、换弹标记保留到本次消费。/metrics 的 droppedInputs 统计被覆盖的状态和投递时拒绝的过期输入。100 是逻辑线程读取上限，网络层仍需处理到达的消息，原有连接限流独立生效。

移动、瞄准和序号取最新值，开火和换弹各合并为一次请求。每名有输入的玩家每帧只调用一次 Battle.accept，随后全房调用一次 Battle.step。举例来说，首名玩家发 50 条，其余九人各发 10 条，首名覆盖 40 条旧状态，所有玩家的最新输入都能在本帧生效。10 是可调整的容量，尚未经过性能调优。

## 重连时谁还能改数据

online、waiting、routes 仅由 lobby 修改。Peer 保存连接和当前房间的输入缓冲区引用，Room.peers 和 Battle 玩家状态由房间线程管理。登录同一账号时，大厅替换旧 Peer 并通知旧客户端断开。迟到的关闭事件用 remove(name, oldPeer) 条件删除，因此不会误删新连接。对应房间执行 join 时替换该玩家的 Slot，重置旧的输入和确认序号，但保留原位置、生命和战绩，再发一份完整快照。

练习时把断点放在 disconnect，同时用第二个窗口登录同一账号。观察 oldPeer 与当前 online 记录的对象身份。再比较“断网后登录”和“结束后登录”两条路径，前者仍能命中 routes，后者进入大厅。

## 从单机向多进程扩展

当前 routes 的值是本 JVM 中的 Room，不能传给另一台机器。若拆分网关与战斗进程，可将 playerId、房间号、战斗节点和会话代次组成外部路由。网关持有 Channel，战斗服持有权威状态。跨机重连还要解决路由失效和旧节点继续写入的问题。这里只讨论扩展思路，仓库没有实现跨节点迁移。

## 分片负载与匹配排队

每个 Shard 每完成 30 个活跃 Tick 发布一次平均耗时与 33.33 ms 帧预算的比值，空闲时清零。指标 shardLoads 按分片编号排列，1 表示用完预算。耗时包含该分片所有房间的推进和广播，不包含等待调度的时间。窗口不重叠，过载时 30 帧可能超过一秒。

大厅分配新房间时优先选择负载最低者，同负载按已分配房间数选择，包含尚未执行 attach 的房间。最低负载达到 0.8 时才检查系统 CPU。CPU 低于 90% 且未到 MAX_SHARDS 时新增一个分片承接新房间。CPU 达到 90% 时暂缓开局。达到分片上限或读不到 CPU 时，最低负载小于 1 仍可开局，否则保留队列，约 100 ms 后重试。等待中的玩家仍能取消。

已有房间保持原分片直至结束，扩容无法立即消除旧分片的慢帧。新增分片保留到停服。阈值是调度参数，实际容量需要压测。
