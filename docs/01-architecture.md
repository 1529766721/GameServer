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
    B->>B: 每帧按入队顺序处理输入，再推进一次战斗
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
4. `Arena.match`。大厅按轮询选一个 Shard，先登记 routes，再把房间交给对应的单线程调度器。双方按照进入顺序交替分队，当前没有按段位排序。
5. `Room.step`。观察线程名 battle-0 或 battle-1。每个分片可以持有多个房间，同一分片的房间依次执行。一个慢房间会影响同分片的其他房间。
6. `Battle.advance` 和 `Battle.hit`。网络线程不直接扣血。调试时看 Player 中的 hp、cooldown、ammo 如何变化，最后在 Room.broadcast 比较快照。

## 从 Channel 到房间消息队列

每条连接有自己的 Channel 和 Pipeline。Worker EventLoop 可以负责多条连接。InputHandler 校验输入序号，读取 Peer.inputs，使用 offer 向当前房间共享的 ArrayBlockingQueue 投递一条消息。多个网络线程生产，固定的分片线程消费。登录、匹配和结算仍走各自的执行器。

每个房间最多缓存 256 条输入。满队列时拒绝新输入，/metrics 的 droppedInputs 加一，EventLoop 不等待腾出容量。这个策略可能丢失短按操作。每帧开始时 RoomInputs.drain 取队列长度与 64 的较小值作为本次预算，余下消息下帧处理，避免持续入队拖住同分片其他房间。容量和预算是初始参数，需结合压测调整。

房间按 FIFO 顺序取消息，检查账号当前绑定的 Peer 与消息来源是否为同一个对象，跳过已移除或已被接管的连接。每条有效输入交给 Battle.accept，随后只调用一次 Battle.step。同帧移动取最后方向，开火和换弹各保留一次触发。逐条接收输入不会让角色一帧移动多次，也不保证每次点击都发射一颗子弹。

## 重连时谁还能改数据

online、waiting、routes 仅由 lobby 修改。Peer 保存连接和当前房间的队列引用，Room.peers 和 Battle 玩家状态由房间线程管理。登录同一账号时，大厅替换旧 Peer 并通知旧客户端断开。迟到的关闭事件用 remove(name, oldPeer) 条件删除，因此不会误删新连接。对应房间执行 join 时重置旧的输入和确认序号，但保留原位置、生命和战绩，再发一份完整快照。

练习时把断点放在 disconnect，同时用第二个窗口登录同一账号。观察 oldPeer 与当前 online 记录的对象身份。再比较“断网后登录”和“结束后登录”两条路径，前者仍能命中 routes，后者进入大厅。

## 从单机向多进程扩展

当前 routes 的值是本 JVM 中的 Room，不能传给另一台机器。若拆分网关与战斗进程，可将 playerId、房间号、战斗节点和会话代次组成外部路由。网关持有 Channel，战斗服持有权威状态。跨机重连还要解决路由失效和旧节点继续写入的问题。这里只讨论扩展思路，仓库没有实现跨节点迁移。
