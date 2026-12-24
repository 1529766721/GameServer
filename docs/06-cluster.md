# Kubernetes 部署与维护

## 第一次启动

使用支持 policy/v1 的 Kubernetes 集群、可用的集群 DNS、动态持久卷和支持 NetworkPolicy 的网络插件。管理机准备 Python 3.9+ 和 kubectl。如果镜像尚未构建，还需要 Docker 和镜像仓库的推送权限。使用独立命名空间。镜像平台需要匹配节点 CPU 架构。

```sh
kubectl config get-contexts
kubectl --context my-cluster get storageclass
docker login registry.example.com
python3 deploy/cluster.py --context my-cluster --namespace arena \
  --image registry.example.com/team/arena:v1 --publish --apply
```

将示例上下文和仓库替换成实际值。已有可拉取的镜像时去掉 `--publish`。私有应用镜像可提前在对应命名空间创建拉取凭据，再加 `--pull-secret registry-auth`。若无默认存储类，首次安装加 `--storage-class 名称 --storage 10Gi`。脚本默认只输出 JSON 清单。指定 `--apply` 才通过 kubectl 写入，指定 `--publish` 才构建并推送镜像。

安装按数据库、区服、网关的顺序进行。每一阶段等待 rollout 完成，默认每阶段最多 20 分钟，可用 `--timeout 60m` 调整。重复应用复用已有密码和持久卷。执行中断后先查看 Pod 事件。若初始化阶段两个 Secret 只建成一个，先确认备份和卷状态，脚本不会覆盖现有凭据。

```sh
kubectl --context my-cluster -n arena get pods,svc,pvc,pdb
kubectl --context my-cluster -n arena port-forward service/arena-edge 8080:8080 9090:9090
```

浏览器打开 [岸线行动](http://127.0.0.1:8080/)。端口转发只通向一个网关 Pod，Pod 替换后需要重新执行。默认不创建公网 IP。对外提供网页时由入口代理终止 TLS，保留 Host 和 WebSocket Upgrade，转发 /、/index.html、/game.js、/style.css 与 /ws 到 arena-edge:8080。不要公开 /metrics、探针、区服或数据库。独立 TCP 使用受保护的四层入口，游戏端口本身不提供 TLS。

## 资源与数据

| 资源 | 默认值 | 职责 |
|---|---|---|
| arena-edge Deployment | 2 个副本 | 网页、WebSocket、TCP、账号分区，单网关连接上限 2500 |
| arena-zone StatefulSet | 2 个副本 | 每区 2 个战斗分片、最多 350 在线、40 个房间 |
| arena-mysql StatefulSet | 1 个副本 | 共享数据库，默认申请 10 GiB 持久卷 |
| arena-db Secret | 首次创建 | 区服 JDBC 地址、用户名和随机密码 |
| arena-root Secret | 首次创建 | MySQL 初始化用的独立管理员密码 |

以上均为配置值。内置 MySQL 是单实例，默认连接上限 200，每区连接池上限 4。节点资源要给系统进程和更新期间额外网关留余量。单副本服务的 PDB 会阻止最后一个 Pod 被自愿驱逐，维护节点前需安排停机或迁移。备份数据库和 Secret，PVC 无法代替备份。修改 Secret 不会同步修改已有数据库密码。不要删除命名空间来升级。

外部 MySQL 模式需要先创建库以及同一命名空间的 `arena-db` Secret，包含 DB_URL、DB_USER、DB_PASSWORD。DB_URL 使用完整的 JDBC MySQL 地址并按数据库要求配置证书。区服初始化需要建表和读写权限。如已把三项参数准备在权限受限的本地文件，可执行以下命令。

```sh
kubectl --context my-cluster create namespace arena-ext
kubectl --context my-cluster -n arena-ext create secret generic arena-db --from-env-file=/secure/arena.env
python3 deploy/cluster.py --context my-cluster --namespace arena-ext --external-db \
  --image registry.example.com/team/arena:v1 --apply
```

数据库连接参数不要提交到仓库。按需执行 [索引脚本](../deploy/mysql-indexes.sql)。不要让两套集群用相同区服 ID 同时写同一数据库。切换数据库前单独迁移数据并停止原写入端。

## 上线、升级与扩容

- 新版本使用新镜像标签，重复部署时保留原有拓扑、存储和数据库选项。区服使用稳定名称 arena-zone-0、arena-zone-1 等，网关基于有序 DNS 列表路由。滚动升级时新旧协议必须兼容。
- /livez 供启动与存活探针使用。/readyz 在两个监听端口启动后就绪。区服后台周期检查数据库，连接故障时暂停开局并撤出就绪端点，已有连接继续处理战斗。网关的就绪状态只代表自身监听。目标区服不可达时返回错误，避免错误改派账号。
- 默认每局 300 秒。正常 SIGTERM 触发区服停止匹配、通知排队玩家、等待最多 330 秒完成房间和结算。Pod 终止宽限期为 365 秒。用 --seconds 调整局长时两段时限联动。接近超时仍可能中断，强制删除、节点故障或进程崩溃无法恢复内存战场。
- 保持区服列表不变可用 --gateways 调整网关数。替换网关会断开对应连接，客户端可重新登录。调整 --zones 必须安排维护窗口，先封闭新登录和匹配，等所有区服的 rooms、waiting、settling 清零，处理完待办，再将 arena-edge 缩到 0 并等待旧 Pod 全部退出。按新数量重新运行安装命令，全部就绪再恢复入口。不要直接单独扩缩区服或混用不同路由表。

## 维护开关

通过命名空间内的 ConfigMap 控制匹配，无需重启区服。以下命令适合 Bash。

```sh
kubectl --context my-cluster -n arena patch configmap arena-control --type merge -p '{"data":{"paused":"true"}}'
```

kubelet 异步更新挂载文件，区服每隔约 5 秒读取。各分区切换时间可能不同，等每个区服的 /metrics 显示 maintenance 为 true 再进行维护。排队玩家会被送回大厅，已有战斗继续运行，允许局内重连。区服仍保持就绪，以便接收重连。部署脚本会保留已有开关。自行应用完整渲染清单时应保留原开关值。结束维护后执行以下命令。

```sh
kubectl --context my-cluster -n arena patch configmap arena-control --type merge -p '{"data":{"paused":"false"}}'
```

## 故障定位

```sh
kubectl --context my-cluster -n arena get events --sort-by=.metadata.creationTimestamp
kubectl --context my-cluster -n arena logs arena-zone-0 --tail=100
kubectl --context my-cluster -n arena logs deployment/arena-edge --tail=100
kubectl --context my-cluster -n arena port-forward pod/arena-zone-0 18080:8080
```

转发后从本机访问 [区服指标](http://127.0.0.1:18080/metrics)。PVC Pending 优先查看存储类，ImagePullBackOff 查看镜像名和拉取凭据，区服反复重启查看数据库权限和网络策略。只生成清单并自行使用 kubectl 时，需要自己管理命名空间、Secret、部署顺序与拓扑切换。
