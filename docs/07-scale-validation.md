# 二进制同步与集群验收

10 万在线的口径是同一时间有 10 万个独立的客户端连接持续战斗。区服维护的离线角色、补位机器人、各轮累计进入人数都不计入。本文记录开发环境的测量与集群验收工具。当前尚无 10 万真实在线通过记录。

## 本机复现

```sh
mvn clean package
python -m unittest discover -s deploy
python scripts/cluster_test.py --players 200 --seconds 60 --io 1
python scripts/cluster_test.py --players 200 --seconds 60 --io 1 --json
java -Xmx2g -jar server/target/server-1.0.jar snapshot-bench 10000 300
```

另可安装 Python Playwright 及 Chromium 后运行 `python scripts/web_cluster_test.py`。CHROME_PATH 可指向本地 Chromium。脚本自动启动隔离 H2、单区和网关，用真实浏览器检查账号注册、同房、收到二进制消息、移动、射击、重连、结算和历史。

## 兼容协议

- 升级顺序为区服、网关、客户端。注册或登录时，浏览器发送 binary=true，TCP 在 Protobuf Request 的第 9 字段请求二进制同步。未声明的连接仍使用原来的 JSON frame 与 delta。机器人默认检查服务端确实返回二进制快照；对旧版可设置 ROBOT_BINARY=false。
- 控制包保持 JSON。新快照在原 TCP 头内使用类型 4001，网关剥除 TCP 头后发送 WebSocket 二进制帧。每条都是完整状态，独立解码。默认战斗 30 Hz、常规广播 15 Hz，首帧、重连与终帧照常广播。
- 单个房间按连接需求每种格式最多编码一次。TCP 二进制玩家共享带包头的 Netty 缓冲区，各连接持有独立读指针。连接写入积压时仍执行原有断开策略。混合房间会同时产生 JSON 和二进制数据。
- 每个分片的首次定时任务按逻辑帧周期错开，降低集中唤醒。NETTY_WORKERS 可配置单个进程的网络工作线程数，范围 1 到 128，服务端默认 4。本机多 JVM 对照脚本默认 --io 1。部署生成器可分别传入 --zone-io 和 --edge-io，请先实测再定值。

所有数值按大端序传输，顺序如下。u8/u16 为无符号整数，i16/i32 为有符号整数，f64 为双精度浮点数。

| 段 | 字段顺序 |
|---|---|
| 头部 20 字节 | 版本 u8 固定 1，tick、left、blue、red 各 i32，玩家数 u8，子弹数 u16 |
| 每个玩家 | 名称字节数 u8，ASCII 名称，team u8，x/y 各 i16，hp/ammo 各 u8，angle f64，kills/deaths 各 i32，respawn/reload 各 i16，ack i32 |
| 每颗子弹 | id i32，x/y 各 i16，team u8 |

## 双区服测试

每轮独立启动网关、两个区服与一个客户端 JVM，单进程最大堆 1 GiB，ActiveProcessorCount=2。全部共享同一台 9 个可用处理器的环境。H2 内存库，回环 TCP。每档预热 5 秒，采样 60 秒。每人目标输入 30 Hz。验收线沿用原测试的输入至少 29.5 Hz、每人至少收到 870 次快照、P99 不超过 100 ms、无输入覆盖、无异常、全员在场。

| 配置 | 人数 | 输入 Hz | 快照 Hz | P99 ms | 丢弃 | 快照正文 B/s/人 | 结果 |
|---|---:|---:|---:|---:|---:|---:|---|
| c011fcd 原版 | 200 | 28.51 | 15.00 | 176 | 0 | 未记录 | 未通过 |
| 错峰后 JSON，4 线程 | 200 | 29.38 | 15.00 | 136 | 9 | 27572.9 | 未通过 |
| 二进制，4 线程 | 200 | 29.59 | 15.00 | 124 | 0 | 8440.2 | 未通过 |
| 共享缓冲区，1 线程 | 100 | 29.97 | 15.00 | 86 | 0 | 8374.4 | 通过 |
| 共享缓冲区，1 线程 | 200 | 29.96 | 15.00 | 91 | 0 | 8431.1 | 通过 |
| 共享缓冲区，1 线程 | 400 | 29.84 | 15.00 | 137 | 0 | 8433.8 | 未通过 |
| 共享缓冲区，1 线程，最终复测 | 200 | 29.59 | 15.00 | 146 | 0 | 8420.1 | 未通过 |

两次 200 人单线程配置实测 P99 分别为 91 和 146 ms，不能认定 200 人长期稳定。最后两轮增加了区服 inBattle 复核，400 人和 200 人均在测量窗口两端与机器人计数相符。表中线程数指每进程 Netty 工作线程数，战斗线程始终为每区两个。原始分桶和各次计数保存在 [07-samples.jsonl](07-samples.jsonl)。运行 `python deploy/replay.py` 可独立复算四次单网络线程测量的 P99 和人均流量。不同轮次的数据不能合并为更高的同时在线人数。

两个 4 线程协议对照组使用同一阶段代码，随后加入 TCP 缓冲区共享和输入解码调整，同时切换线程数。快照正文计数不包含协议头、TLS、重传和网关转发。两次 200 人四线程测试中，二进制正文比 JSON 少约 69%。各组输入与运行时调度有差异，不能把延迟变化全部归因于协议。独立单测对完全相同的 150 帧进行全量编码，二进制共 66747 字节，JSON 共 225743 字节，逐字段解码一致。

离线基准使用 10000 个独立 Battle、100000 个角色，推进 300 帧，处理 3000 万条输入，每两帧编码一次完整房间快照。模拟 10 秒耗时 9.166 秒，共编码 710113500 字节。若所有玩家都在线，每份发给 10 个玩家，相当于 7101135000 字节正文。这里没有开启 10 万连接，也没有网关转发、JDBC、实际包头或客户端解析开销。

## 独立压测命名空间中的验收

沿用 [06 的集群准备步骤](06-cluster.md)，重新生成 --bench 部署清单。新版 NetworkPolicy 仅在测试模板中为带 arena-observer 标签的 Pod 开放区服指标端口。观察程序无需 Kubernetes API 权限。压测 Job 改为 Indexed 模式，每个进程在同一 UTC 时刻开始采样。所有参与节点须预先同步时钟。为镜像拉取、注册、匹配和预热留出时间。先运行小档位，验证节点和数据库余量后再逐级扩容。

以下示例假设已在独立测试集群启动 2 个区服，使用一次性数据库。替换镜像名，先确认资源配额。生成 JSON 本身不会部署。创建 Job 会在所选集群上消耗资源。

```sh
python deploy/bench.py --image registry.example/arena:v2 --workers 2 --players 50 --start $(($(date +%s)+300)) --seconds 60 > sample.json
kubectl -n arena-bench create -f sample.json
kubectl -n arena-bench get job arena-sample -o json > live-job.json
python deploy/observe.py live-job.json --zones 2 > observer.json
kubectl -n arena-bench create -f observer.json
```

等待两项任务结束，保留所有 Pod 的输出，包括失败进程。观察任务镜像可用 --image 指定组织已批准的 Python 3.12 镜像。采样期间避免其他玩家使用同一套区服。再次试验时另建隔离环境或归档上轮数据并确保旧房间结束、旧任务不再运行。

```sh
JOB_UID=$(kubectl -n arena-bench get job arena-sample -o jsonpath='{.metadata.uid}')
kubectl -n arena-bench logs -l batch.kubernetes.io/controller-uid="$JOB_UID" --tail=-1 > clients.log
kubectl -n arena-bench logs job/arena-observer --tail=-1 > zones.log
python deploy/report.py live-job.json clients.log --uid "$JOB_UID" --observer zones.log
```

- 客户端输出每毫秒桶的间隔计数。汇总时检查 UID、唯一的进程序号、目标人数、在场人数、共同采样时间、误差不超过 250 ms、每人至少有一帧，以及间隔数等于帧数减人数。P99 在合并后的分布上计算。任一进程掉线、缺失或不达标都会影响结论。仅客户端检查不能证明区服状态。
- 服务端观察任务在测量开始后约 1 秒、随后每 10 秒和结束前约 4 秒从各区读取指标。inBattle 只统计仍挂在房间中的玩家会话，不含补位机器人。观察程序检查区服重启、计数器回退、实际战斗人数、输入丢弃、结算错误，并记录等待数与慢帧增量。采样不是持续监控，仍需核查登录峰值、分片耗时、资源余量和跨局存储。
- 只有传入 --observer 且双方满足检查时才输出 combinedChecks=PASS。运行测试前还应验证 Job 对应的区服数量、节点资源和时钟。压测程序的 --workers 400 --players 250 描述的是申请的 10 万客户端。deploy 目录下的 400 进程和 400 区服单测只构造统计样本，不会建立这些连接。

本次开发验证完成 25 个 Java 测试、7 个 Python 测试、Chromium 经网关双人同局与重连结算回归。Kubernetes 部署与 Job 仅验证了模板、合成报告和统计逻辑，未接入真实集群或生产数据库。
