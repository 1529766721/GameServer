"""Headless browser smoke test of the WebSocket-to-TCP gateway with a disposable zone."""
from contextlib import ExitStack
import os
from pathlib import Path
import subprocess
import sys

from cluster_test import serve


def main():
    here = Path(__file__).resolve().parent
    jar = here.parent / "server/target/server-1.0.jar"
    cmd = ["java", "-Xmx512m", "-jar", str(jar)]
    env = dict(os.environ, BIND="127.0.0.1", DB_URL="jdbc:h2:mem:browser;MODE=MySQL",
               DB_USER="sa", DB_PASSWORD="", REDIS_HOST="", GAME_SECONDS="25", MATCH_WAIT_MS="4000")
    with ExitStack() as stack:
        _, backend = serve(stack, cmd, env)
        web, _ = serve(stack, cmd, dict(env, ZONES=f"127.0.0.1:{backend}"), "gateway")
        subprocess.run([sys.executable, str(here / "browser_smoke.py")],
                       env=dict(env, WEB_PORT=str(web)), check=True, timeout=120)


if __name__ == "__main__":
    main()
