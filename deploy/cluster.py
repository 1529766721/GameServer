"""Render Kubernetes resources by default. Only --apply contacts the selected context."""
import argparse
import json
import re
import secrets
import subprocess
import sys


def resource(kind, name, spec, api="v1"):
    return dict(apiVersion=api, kind=kind, metadata={"name": name}, spec=spec)


def secret(name, key, source=None):
    return dict(name=name, valueFrom={"secretKeyRef": {"name": source or "arena-db", "key": key}})


def restrict(name, source, port):
    rule = {"from": [{"podSelector": {"matchLabels": {"app": source}}}],
            "ports": [{"protocol": "TCP", "port": port}]}
    return resource("NetworkPolicy", name,
                    dict(podSelector={"matchLabels": {"app": name}}, policyTypes=["Ingress"],
                         ingress=[rule]), "networking.k8s.io/v1")


def database(opts):
    labels = {"app": "arena-mysql"}
    service = resource("Service", "arena-mysql", dict(clusterIP="None", selector=labels,
                                                      ports=[dict(port=3306, name="mysql")]))
    volume = dict(accessModes=["ReadWriteOnce"], resources={"requests": {"storage": opts.storage}})
    if opts.storage_class:
        volume["storageClassName"] = opts.storage_class
    # A subdirectory avoids lost+found on a newly formatted persistent disk.
    container = dict(name="mysql", image=opts.mysql_image,
                     args=["--max-connections=200"],
                     env=[dict(name="MYSQL_DATABASE", value="arena"),
                          secret("MYSQL_USER", "DB_USER"), secret("MYSQL_PASSWORD", "DB_PASSWORD"),
                          secret("MYSQL_ROOT_PASSWORD", "MYSQL_ROOT_PASSWORD", "arena-root")],
                     ports=[dict(containerPort=3306)],
                     volumeMounts=[dict(name="data", mountPath="/var/lib/mysql", subPath="mysql")],
                     resources={"requests": {"cpu": "250m", "memory": "512Mi"},
                                "limits": {"memory": "2Gi"}},
                     startupProbe=dict(tcpSocket={"port": 3306}, periodSeconds=5, failureThreshold=90),
                     readinessProbe=dict(tcpSocket={"port": 3306}, periodSeconds=5),
                     livenessProbe=dict(tcpSocket={"port": 3306}, periodSeconds=10, failureThreshold=6))
    pod = dict(automountServiceAccountToken=False, containers=[container], terminationGracePeriodSeconds=90)
    spec = dict(serviceName="arena-mysql", replicas=1, selector={"matchLabels": labels},
                template=dict(metadata={"labels": labels}, spec=pod),
                volumeClaimTemplates=[dict(metadata={"name": "data"}, spec=volume)])
    return [restrict("arena-mysql", "arena-zone", 3306), service,
            resource("StatefulSet", "arena-mysql", spec, "apps/v1")]


def game(opts, edge):
    name = "arena-edge" if edge else "arena-zone"
    labels = {"app": name}
    settings = dict(BIND="0.0.0.0", NETTY_WORKERS=opts.edge_io if edge else opts.zone_io,
                    JAVA_TOOL_OPTIONS="-Xms128m -Xmx768m -XX:MaxDirectMemorySize=256m")
    if edge:
        settings.update(GATEWAY_LIMIT=2500,
                        ZONES=",".join(f"arena-zone-{i}.arena-zone:9090" for i in range(opts.zones)))
    else:
        settings.update(MAINTENANCE_FILE="/etc/arena/paused", SHARDS=2, MAX_ROOMS=40, MAX_ONLINE=350, DB_POOL=4, MATCH_BATCH=16,
                        GAME_SECONDS=opts.seconds, DRAIN_SECONDS=opts.seconds + 30)
    env = [dict(name=k, value=str(v)) for k, v in settings.items()]
    if not edge:
        env.append(dict(name="ZONE_ID", valueFrom={"fieldRef": {"fieldPath": "metadata.name"}}))
        env.extend(secret(k, k) for k in ("DB_URL", "DB_USER", "DB_PASSWORD"))
    live = {"path": "/livez", "port": 8080}
    container = dict(name="game", image=opts.image, args=["gateway"] if edge else [], env=env,
                     ports=[{"containerPort": 8080}, {"containerPort": 9090}],
                     startupProbe=dict(httpGet=live, periodSeconds=3, failureThreshold=60),
                     readinessProbe=dict(httpGet={"path": "/readyz", "port": 8080},
                                         periodSeconds=3, failureThreshold=2, timeoutSeconds=2),
                     livenessProbe=dict(httpGet=live, periodSeconds=10, failureThreshold=6, timeoutSeconds=3),
                     resources={"requests": {"cpu": "500m", "memory": "512Mi"},
                                "limits": {"memory": "1536Mi"}},
                     securityContext=dict(runAsNonRoot=True, runAsUser=10001, readOnlyRootFilesystem=True,
                                          allowPrivilegeEscalation=False, capabilities={"drop": ["ALL"]}),
                     volumeMounts=[dict(name="tmp", mountPath="/tmp")])
    pod = dict(automountServiceAccountToken=False, terminationGracePeriodSeconds=45 if edge else opts.seconds+65,
               containers=[container], volumes=[dict(name="tmp", emptyDir={"sizeLimit": "128Mi"})],
               topologySpreadConstraints=[dict(maxSkew=1, topologyKey="kubernetes.io/hostname",
                                               whenUnsatisfiable="ScheduleAnyway", labelSelector={"matchLabels": labels})])
    if not edge:
        container["volumeMounts"].append(dict(name="control", mountPath="/etc/arena", readOnly=True))
        pod["volumes"].append(dict(name="control", configMap={"name": "arena-control"}))
    if opts.pull_secret:
        pod["imagePullSecrets"] = [{"name": opts.pull_secret}]
    spec = dict(replicas=opts.gateways if edge else opts.zones, selector={"matchLabels": labels},
                template=dict(metadata={"labels": labels}, spec=pod))
    svc = dict(selector=labels, ports=[dict(name="http", port=8080), dict(name="game", port=9090)])
    resources = []
    if edge:
        spec["strategy"] = dict(type="RollingUpdate", rollingUpdate=dict(maxSurge=1, maxUnavailable=0))
    else:
        svc["clusterIP"] = "None"
        spec.update(serviceName=name, podManagementPolicy="Parallel", updateStrategy={"type": "RollingUpdate"})
        resources.append(restrict(name, "arena-edge", 9090))
    resources.append(resource("Service", name, svc))
    resources.append(resource("PodDisruptionBudget", name,
                              dict(maxUnavailable=1 if spec["replicas"] > 1 else 0,
                                   selector={"matchLabels": labels}), "policy/v1"))
    resources.append(resource("Deployment" if edge else "StatefulSet", name, spec, "apps/v1"))
    return resources


def groups(opts):
    stages = ([] if opts.external_db else [database(opts)]) + [game(opts, False), game(opts, True)]
    stages[-2].insert(0, dict(apiVersion="v1", kind="ConfigMap", metadata={"name": "arena-control"},
                              data={"paused": "false"}))
    for stage in stages:
        for obj in stage:
            obj["metadata"]["namespace"] = opts.namespace
    return stages


def install(opts, stages):
    ns = opts.namespace
    cmd = ["kubectl", "--context", opts.context, "-n", ns]

    def run(*args, data=None, capture=False):
        return subprocess.run([*cmd, *args], input=json.dumps(data) if data else None,
                              text=True, check=True, stdout=subprocess.PIPE if capture else None).stdout

    def get(kind, name, field="metadata.name"):
        return run("get", kind, name, "--ignore-not-found", "-o", "jsonpath={."+field+"}",
                   capture=True).strip()

    if not get("namespace", ns):
        run("create", "namespace", ns)
    count = get("statefulset", "arena-zone", "spec.replicas")
    edges = get("deployment", "arena-edge", "spec.replicas")
    if edges and (not count or int(count) != opts.zones) and (
            int(edges) or get("deployment", "arena-edge", "status.replicas") not in ("", "0")):
        raise SystemExit("区服数量改变前请在维护窗口排空所有房间并停止网关，禁止混用两套路由。")
    if opts.external_db:
        if not get("secret", "arena-db") or get("statefulset", "arena-mysql"):
            raise SystemExit("外部模式需要预建 arena-db，不能直接切换运行中的内置数据库。")
    else:
        have_db = get("secret", "arena-db")
        have_root = get("secret", "arena-root")
        if not have_db or not have_root:
            if have_db or have_root or count or get("pvc", "data-arena-mysql-0") or get("statefulset", "arena-mysql"):
                raise SystemExit("数据库已有资源，缺失的 Secret 请从备份恢复。")
            jdbc = ("jdbc:mysql://arena-mysql:3306/arena?sslMode=REQUIRED"
                    "&connectTimeout=5000&socketTimeout=10000")
            for name, values in [("arena-root", dict(MYSQL_ROOT_PASSWORD=secrets.token_urlsafe(36))),
                                 ("arena-db", dict(DB_URL=jdbc, DB_USER="arena",
                                                   DB_PASSWORD=secrets.token_urlsafe(36)))]:
                run("create", "-f", "-", data=dict(apiVersion="v1", kind="Secret", type="Opaque",
                                                   metadata=dict(name=name, namespace=ns), stringData=values))
    for stage in stages:
        # 更新应用不重置运维人员设置的维护开关。
        if stage[0]["kind"] == "ConfigMap" and get("configmap", "arena-control"):
            stage = stage[1:]
        run("apply", "-f", "-", data=dict(apiVersion="v1", kind="List", items=stage))
        target = stage[-1]
        run("rollout", "status", target["kind"].lower()+"/"+target["metadata"]["name"],
            "--timeout="+opts.timeout)
    print(f"kubectl --context {opts.context} -n {ns} port-forward service/arena-edge 8080:8080 9090:9090")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--image", required=True)
    p.add_argument("--namespace", default="arena")
    p.add_argument("--zones", type=int, default=2)
    p.add_argument("--gateways", type=int, default=2)
    p.add_argument("--zone-io", type=int, default=2)
    p.add_argument("--edge-io", type=int, default=2)
    p.add_argument("--seconds", type=int, default=300)
    p.add_argument("--external-db", action="store_true")
    p.add_argument("--storage", default="10Gi")
    p.add_argument("--storage-class")
    p.add_argument("--mysql-image", default="mysql:8.4")
    p.add_argument("--pull-secret")
    p.add_argument("--apply", action="store_true")
    p.add_argument("--publish", action="store_true", help="Build and push this checkout before --apply")
    p.add_argument("--context")
    p.add_argument("--timeout", default="20m")
    opts = p.parse_args()
    if opts.apply and not opts.context:
        p.error("--apply 需要显式指定 --context")
    if not re.fullmatch(r"[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?", opts.namespace):
        p.error("invalid namespace")
    if not (1 <= opts.zones <= 1000 and 1 <= opts.gateways <= 500 and 1 <= opts.seconds <= 3600
            and 1 <= opts.zone_io <= 128 and 1 <= opts.edge_io <= 128):
        p.error("invalid replica count, match length or I/O worker count")
    if not opts.external_db and opts.zones > 40:
        print("提示：内置库限制为 200 个连接，大规模部署建议使用 --external-db。", file=sys.stderr)
    if opts.publish and not opts.apply:
        p.error("--publish requires --apply")
    if opts.publish and opts.image.startswith("-"):
        p.error("invalid image")
    if opts.publish:
        from pathlib import Path
        root = Path(__file__).resolve().parents[1]
        subprocess.run(["docker", "build", "-t", opts.image, str(root)], check=True)
        subprocess.run(["docker", "push", opts.image], check=True)
    stages = groups(opts)
    if opts.apply:
        install(opts, stages)
    else:
        print(json.dumps(dict(apiVersion="v1", kind="List", items=sum(stages, [])), indent=2))
