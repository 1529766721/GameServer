"""Run the real server and TCP bots in separate local JVMs with a disposable H2 DB."""
import argparse
import http.client
import json
import os
from pathlib import Path
import socket
import subprocess
import time


def metrics(port):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request("GET", "/metrics")
        return json.load(conn.getresponse())
    finally:
        conn.close()


def ports():
    with socket.socket() as web, socket.socket() as tcp:
        for sock in (web, tcp):
            sock.bind(("127.0.0.1", 0))
        return web.getsockname()[1], tcp.getsockname()[1]


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def assess(row, seconds, before, after):
    n = int(row["target"])
    slow = after["slowShards"] - before["slowShards"]
    dropped = after["droppedInputs"] - before["droppedInputs"]
    ok = (
        row["complete"] == "true" and int(row["errors"]) == 0
        and int(row["active"]) == before["online"] == after["online"] == n
        and before["rooms"] == after["rooms"] == n // 10
        and float(row["inputHz"]) >= 29.5
        and int(row["minFrames"]) >= seconds * 14.5
        and 0 < int(row["p99Ms"]) <= 100 and dropped == 0
    )
    ticks = (after["roomTicks"] - before["roomTicks"]) / (seconds * max(1, n // 10))
    print(f"online={before['online']}->{after['online']} approxRoomHz={ticks:.2f} rooms={after['rooms']} slowDelta={slow} droppedDelta={dropped} "
          f"quality={'PASS' if ok else 'FAIL'}", flush=True)
    return ok


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("levels", nargs="?", default="10,50,100")
    parser.add_argument("seconds", nargs="?", type=int, default=60)
    parser.add_argument("warmup", nargs="?", type=int, default=5)
    args = parser.parse_args()
    levels = [int(x) for x in args.levels.split(",")]
    if any(x % 10 or not 10 <= x <= 1000 for x in levels) or levels != sorted(set(levels)):
        parser.error("use increasing multiples of ten, up to 1000")
    if not (1 <= args.seconds <= 1800 and 0 <= args.warmup <= 300):
        parser.error("invalid timing")
    if len(levels) * (args.seconds + args.warmup) >= 3600:
        parser.error("shorten the test to fit a single match including login time")
    jar = Path(__file__).resolve().parents[1] / "server/target/server-1.0.jar"
    if not jar.is_file():
        parser.error("run mvn clean package first")
    web, tcp = ports()
    env = dict(os.environ, BIND="127.0.0.1", WEB_PORT=str(web), TCP_PORT=str(tcp),
               REDIS_HOST="", DB_URL="jdbc:h2:mem:load;MODE=MySQL", DB_USER="sa",
               DB_PASSWORD="", GAME_SECONDS="3600", MATCH_WAIT_MS="6000")
    cmd = ["java", "-Xms512m", "-Xmx2g", "-jar", str(jar)]
    server = subprocess.Popen(cmd, env=env)
    try:
        for _ in range(200):
            if server.poll() is not None:
                raise RuntimeError("server exited before startup")
            try:
                metrics(web)
                break
            except OSError:
                time.sleep(.15)
        else:
            raise TimeoutError("server startup timed out")
        robot = subprocess.Popen(cmd + ["robot", args.levels, str(args.seconds), str(args.warmup)],
                                 env=dict(env, ROBOT_METRICS_ACK="1"), stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, text=True)
        try:
            passed = []
            for line in robot.stdout:
                print(line.strip(), flush=True)
                if line.startswith("begin="):
                    before = metrics(web)
                elif line.startswith("target="):
                    row = dict(x.split("=", 1) for x in line.split())
                    if assess(row, args.seconds, before, metrics(web)):
                        passed.append(int(row["target"]))
                    robot.stdin.write("+")
                    robot.stdin.flush()
            code = robot.wait()
            print("passedLevels=", passed)
            return code or (0 if passed == levels else 2)
        finally:
            stop(robot)
    finally:
        stop(server)


if __name__ == "__main__":
    raise SystemExit(main())
