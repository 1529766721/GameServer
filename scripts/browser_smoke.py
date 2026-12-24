"""在专用测试库运行。需要启动 GAME_SECONDS=25、MATCH_WAIT_MS=4000 的服务。"""
import os
from uuid import uuid4
from playwright.sync_api import sync_playwright

with sync_playwright() as playwright:
    browser = playwright.chromium.launch(
        executable_path=os.getenv("CHROME_PATH"),
        args=["--no-zygote", "--disable-gpu", "--disable-software-rasterizer", "--no-proxy-server"],
    )
    suffix = uuid4().hex[:7]
    password = uuid4().hex

    def login(name, op):
        page = browser.new_page(viewport={"width": 1100, "height": 780})
        page.goto("http://127.0.0.1:" + os.getenv("WEB_PORT", "8080") + "/")
        page.evaluate("""() => {
          window.binaryFrames = 0;
          socket.addEventListener('message', event => {
            if (event.data instanceof ArrayBuffer) window.binaryFrames++;
          });
        }""")
        page.wait_for_function("socket.readyState === 1")
        page.fill("#name", name)
        page.fill("#password", password)
        page.click("[value=" + op + "]")
        page.wait_for_function("!!me")
        return page

    first = login("a" + suffix, "register")
    second = login("b" + suffix, "register")
    first.click("#match")
    second.click("#match")
    first.wait_for_function("active && current && current.tick > 5")
    assert first.evaluate("window.binaryFrames > 0")
    assert first.evaluate("current.players.some(p => p.name === 'b" + suffix + "')")
    room = first.inner_text("#status")
    first.mouse.move(840, 400)
    first.mouse.down()
    first.keyboard.down("d")
    first.wait_for_function("current.players.some(p => p.name===me && p.x!==80 && p.ammo<12)")
    first.keyboard.up("d")
    first.mouse.up()
    resumed = login("a" + suffix, "login")
    resumed.wait_for_function("active && current && current.tick > 10")
    assert resumed.evaluate("window.binaryFrames > 0")
    assert resumed.inner_text("#status") == room
    first.wait_for_function("!retry")
    resumed.wait_for_function("document.querySelector('#hint').textContent.includes('已入账')", timeout=45000)
    resumed.click("#stats")
    resumed.wait_for_selector("#board")
    assert "杀" in resumed.inner_text("#history")
    print(room, "双人同房、移动、射击、顶号重连、结算和历史查询通过")
    browser.close()
