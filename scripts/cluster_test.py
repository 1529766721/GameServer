"""Isolated multi-JVM regression: two or more arenas behind the real Netty gateway."""
import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import subprocess
import time

from load_test import assess, metrics, ports, stop


def serve(stack, cmd, env, *args):
    web, tcp = ports()
    proc = subprocess.Popen(cmd + list(args), env=dict(env, WEB_PORT=str(web), TCP_PORT=str(tcp)))
    stack.callback(stop, proc)
    for _ in range(200):
        if proc.poll() is not None:
            raise RuntimeError("server exited during startup")
        try:
            metrics(web)
            return web, tcp
        except OSError:
            time.sleep(.15)
    raise TimeoutError("JVM startup timed out")


def sample(nodes):
    rows = [metrics(web) for web, _ in nodes]
    print("zoneOnline=", [r["online"] for r in rows], "inBattle=",
          [r["inBattle"] for r in rows], flush=True)
    return {k: sum(r[k] for r in rows) for k in rows[0]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zones", type=int, default=2, choices=range(2, 9))
    parser.add_argument("--players", type=int, default=100)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--json", action="store_true", help="legacy JSON comparison")
    parser.add_argument("--io", type=int, choices=range(1, 9), default=1,
                        help="Netty I/O threads per gateway and zone")
    args = parser.parse_args()
    if not 10 * args.zones <= args.players <= 1000 or args.players % 10:
        parser.error("require at least one full room per zone, up to 1000 players")
    if not 1 <= args.seconds <= 1800:
        parser.error("seconds must be in 1..1800")
    jar = Path(__file__).resolve().parents[1] / "server/target/server-1.0.jar"
    cmd = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx1g", "-jar", str(jar)]
    env = dict(os.environ, NETTY_WORKERS=str(args.io), BIND="127.0.0.1", DB_URL="jdbc:h2:mem:load;MODE=MySQL",
               DB_USER="sa", DB_PASSWORD="", REDIS_HOST="", GAME_SECONDS="3600",
               MATCH_WAIT_MS="6000", MAX_ROOMS="100", MAX_ONLINE="1000")
    with ExitStack() as stack:
        nodes = [serve(stack, cmd, dict(env, ZONE_ID=f"zone-{i}")) for i in range(args.zones)]
        endpoints = ",".join(f"127.0.0.1:{tcp}" for _, tcp in nodes)
        web, tcp = serve(stack, cmd, dict(env, ZONES=endpoints), "gateway")
        bot = subprocess.Popen(cmd + ["robot", str(args.players), str(args.seconds), "5"],
                               env=dict(env, TCP_PORT=str(tcp), ROBOT_ZONES=endpoints,
                                        ROBOT_METRICS_ACK="1", ROBOT_BINARY=str(not args.json).lower()),
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        stack.callback(stop, bot)
        passed = False
        for line in bot.stdout:
            print(line.strip(), flush=True)
            if line.startswith("begin="):
                before = sample(nodes)
            elif line.startswith("target="):
                after = sample(nodes)
                edge = metrics(web)
                payload = after["snapshotPayloadBytes"] - before["snapshotPayloadBytes"]
                print(f"binary={not args.json} snapshotBytes={payload} "
                      f"payloadBpsPerPlayer={payload / args.seconds / args.players:.1f}")
                print("gateway=", edge, flush=True)
                row = dict(x.split("=", 1) for x in line.split())
                passed = assess(row, args.seconds, before, after)
                passed &= (before["inBattle"] == after["inBattle"] == args.players
                           and before["bootMillis"] == after["bootMillis"]
                           and after["failedSettlements"] == before["failedSettlements"]
                           and edge["connections"] == args.players and
                           edge["upstreamErrors"] == edge["overload"] == 0)
                print("combinedChecks=" + ("PASS" if passed else "FAIL"), flush=True)
                bot.stdin.write("+")
                bot.stdin.flush()
        return bot.wait() or (0 if passed else 2)


if __name__ == "__main__":
    raise SystemExit(main())
