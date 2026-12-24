# 02 · 从字节流到玩家输入

## 两个入口

| 地址 | 请求 | 回包 |
|---|---|---|
| ws://127.0.0.1:8080/ws | UTF-8 JSON 文本帧 | JSON 控制帧、二进制或 JSON 快照 |
| 127.0.0.1:9090 | 16 字节头 + Protobuf | 16 字节头 + JSON 或二进制快照 |

浏览器看 Network → WS → Messages。TCP 看 Wire.body、Wire.decode、Snapshot.encode。两种入口最终使用同一个 Wire.Request。TCP 请求字段定义见 [arena.proto](arena.proto)。项目直接使用 Protobuf 的 CodedInputStream 和 CodedOutputStream，不要求安装 protoc。修改字段时保持已有编号和类型兼容，同时更新协议文件和读写器。

## TCP 包头

全部使用网络字节序。下表偏移从 0 计数。

| 偏移 | 长度 | 字段 | 值 |
|---|---:|---|---|
| 0 | 2 | magic | 0x4152 |
| 2 | 1 | version | 1 |
| 3 | 1 | flags | 请求 0，响应 1 |
| 4 | 4 | messageId | 请求见下表，JSON 响应 4000，二进制快照 4001 |
| 8 | 4 | seq | 输入从 1 递增，其余可为 0，响应头为 0 |
| 12 | 4 | length | 正文长度，不含头 |
| 16 | N | body | 对应方向编码的正文 |

例如 ping 的 Protobuf 数据是字段 1、长度 4、字符串 ping。总长 22 字节。

```text
41 52 01 00 00 00 03 eb 00 00 00 00 00 00 00 06 0a 04 70 69 6e 67
```

`LengthFieldBasedFrameDecoder(4096,12,4,0,0)` 在偏移 12 读取 4 字节长度。长度字段刚好结束于头部末尾，所以调整值为 0，保留整个头用于校验。只到 13 字节时还读不出长度，解码器等待下一批。若下次同时包含剩余 9 字节和另一整包，就能依次交付两帧。可在 WireTest 中观察这个过程。TCP 入站最大总长 4096，WebSocket 单帧最大 4096，不接受客户端分片消息。

## 操作速查

| op | TCP ID | 字段和作用 |
|---|---:|---|
| login | 1001 | name、password，成功后返回 welcome |
| register | 1002 | 新建账号并登录 |
| ping | 1003 | 保持活跃，响应 pong |
| match | 2001 | 加入队列，返回 waiting |
| cancel | 2002 | 未成局时退出队列，返回 lobby |
| stats | 2003 | 查询 leaders 与 history |
| input | 3001 | dx、dy、angle、fire、reload；TCP 的 seq 位于包头 |

WebSocket 输入示例，角度为弧度，正 x 向右，正 y 向下。

```json
{"op":"input","seq":57,"dx":1,"dy":0,"angle":0.25,"fire":true,"reload":false}
```

方向分量限制在 [-1,1]，斜向移动会归一化。不能由客户端指定开枪者身份、伤害值或目标血量。seq 在一条连接内持续增加，重新匹配也不能归零。浏览器约每 10 秒发一次 ping，连续 35 秒无入站数据将被关闭。单连接在一个计数窗口内超过 90 条消息也会关闭。发送积压到 Channel 不可写时关闭慢连接，允许重新认证恢复。

## 如何读同步消息

JSON 响应格式为 `{"type":"...","data":...}`。start 包含房间 ID、墙体、地图大小和 Tick 频率。frame 包含 tick、left、blue、red、players 和 shots，left 的单位是帧。玩家 ack 表示最近采纳的输入序号。

delta 的 base 必须等于客户端上一份快照的 tick。按 name 替换本次变化的玩家，保留未变化玩家，shots 整表替换。基线不匹配时忽略增量，等待下一份全量。由于每个玩家的 ack、角度等也会频繁变化，增量未必比全量小。用开发者工具对比两者实际字节数。

end 返回本局真人的战绩列表。saved 表示该局的 SQL 事务处理成功。kick 表示另一连接接管账号，浏览器停止重连。error 表示当前操作失败。不要把包含认证消息的网络记录上传到公共仓库。

## 二进制状态同步

注册或登录时声明 `binary=true`，Protobuf 对应字段 9。WebSocket 直接发送完整的二进制负载，TCP 在前面加 16 字节头。每帧独立解码。房间按实际需要分别编码两种格式，TCP 同房玩家共享只读数据，各自推进读指针。

所有字段使用大端序。头部 20 字节依次为版本 u8、tick/left/blue/red 四个 i32、人数 u8、子弹数 u16。随后每名玩家依次编码名字长度 u8、ASCII 名字、队伍 u8、坐标两个 i16、血量和弹药两个 u8、角度 f64、击杀和死亡两个 i32、复活与换弹两个 i16、ack i32。最后每颗子弹编码 id i32、坐标两个 i16、队伍 u8。实现见 Snapshot.java 与 game.js。
