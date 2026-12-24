"""Render a private Kubernetes List to stdout. Does not contact a cluster."""
import argparse
import json


def resource(kind, name, spec, api="v1"):
    return dict(apiVersion=api, kind=kind, metadata={"name": name}, spec=spec)


def service(name, headless=False):
    spec = dict(selector={"app": name},
                ports=[dict(name="http", port=8080), dict(name="game", port=9090)])
    if headless:
        spec["clusterIP"] = "None"
    return resource("Service", name, spec)


def workload(name, count, image, settings, edge):
    env = [dict(name=k, value=str(v)) for k, v in settings.items()]
    if not edge:
        env.append(dict(name="ZONE_ID", valueFrom={"fieldRef": {"fieldPath": "metadata.name"}}))
        for key in ("DB_URL", "DB_USER", "DB_PASSWORD"):
            env.append(dict(name=key, valueFrom={"secretKeyRef": {"name": "arena-db", "key": key}}))
    app = {"app": name}
    container = dict(name="game", image=image, args=["gateway"] if edge else [], env=env,
                     ports=[{"containerPort": 8080}, {"containerPort": 9090}],
                     readinessProbe={"httpGet": {"path": "/metrics", "port": 8080}, "periodSeconds": 5},
                     resources={"requests": {"cpu": "2", "memory": "2Gi"},
                                "limits": {"memory": "3Gi"}},
                     securityContext={"allowPrivilegeEscalation": False, "runAsNonRoot": True,
                                      "capabilities": {"drop": ["ALL"]}})
    pod = dict(automountServiceAccountToken=False, terminationGracePeriodSeconds=45,
               containers=[container],
               topologySpreadConstraints=[dict(maxSkew=1, topologyKey="kubernetes.io/hostname",
                                               whenUnsatisfiable="ScheduleAnyway",
                                               labelSelector={"matchLabels": app})])
    spec = dict(replicas=count, selector={"matchLabels": app},
                template=dict(metadata={"labels": app}, spec=pod))
    if not edge:
        # 区服升级由运维在对局排空后逐个执行，避免普通镜像更新直接中止战斗。
        spec.update(serviceName=name, podManagementPolicy="Parallel", updateStrategy={"type": "OnDelete"})
    return resource("Deployment" if edge else "StatefulSet", name, spec, "apps/v1")


def manifest(image, zones, gateways, bench=False, zone_io=4, edge_io=4):
    if not (1 <= zones <= 1000 and 1 <= gateways <= 500):
        raise ValueError("invalid replica count")
    if not (1 <= zone_io <= 128 and 1 <= edge_io <= 128):
        raise ValueError("invalid worker count")
    endpoints = ",".join(f"arena-zone-{i}.arena-zone:9090" for i in range(zones))
    base = dict(BIND="0.0.0.0", JAVA_TOOL_OPTIONS="-Xms512m -Xmx1536m -XX:MaxDirectMemorySize=768m")
    policy = dict(podSelector={"matchLabels": {"app": "arena-zone"}}, policyTypes=["Ingress"],
                  ingress=[{"from": [{"podSelector": {"matchLabels": {"app": "arena-edge"}}}],
                            "ports": [{"protocol": "TCP", "port": 9090}]}])
    result = dict(apiVersion="v1", kind="List", items=[
        resource("NetworkPolicy", "private-zones", policy, "networking.k8s.io/v1"),
        service("arena-zone", True),
        workload("arena-zone", zones, image,
                 dict(base, NETTY_WORKERS=zone_io, SHARDS=2, MAX_ROOMS=40, MAX_ONLINE=350, DB_POOL=4, MATCH_BATCH=16), False),
        service("arena-edge"),
        workload("arena-edge", gateways, image,
                 dict(base, NETTY_WORKERS=edge_io, ZONES=endpoints, GATEWAY_LIMIT=2500), True)])
    if bench:
        policy["ingress"].append({
            "from": [{"podSelector": {"matchLabels": {"app": "arena-observer"}}}],
            "ports": [{"protocol": "TCP", "port": 8080}]})
        for resource_item in result["items"]:
            resource_item["metadata"]["namespace"] = "arena-bench"
            if resource_item["kind"] == "StatefulSet":
                container = resource_item["spec"]["template"]["spec"]["containers"][0]
                container["env"].append(dict(name="GAME_SECONDS", value="3600"))
                for var in container["env"]:
                    if "secretKeyRef" in var.get("valueFrom", {}):
                        var["valueFrom"]["secretKeyRef"]["name"] = "arena-test-db"
    return result


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--image", required=True)
    args.add_argument("--zones", type=int, default=2)
    args.add_argument("--gateways", type=int, default=2)
    args.add_argument("--bench", action="store_true")
    args.add_argument("--zone-io", type=int, default=4)
    args.add_argument("--edge-io", type=int, default=4)
    opts = args.parse_args()
    print(json.dumps(manifest(opts.image, opts.zones, opts.gateways, opts.bench, opts.zone_io, opts.edge_io), indent=2))
