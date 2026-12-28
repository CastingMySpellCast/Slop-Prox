"""Offline Chromium smoke test with Playwright. Pass an optional standalone HTML path."""
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ASSETS = Path(__file__).resolve().parents[2] / "app/src/main/assets/viewer"
ORIGIN = "https://appassets.androidplatform.net/viewer/"
MIME = {"index.html": "text/html", "reader.glb": "model/gltf-binary",
        "viewer.css": "text/css", "viewer.js": "text/javascript"}


def verify(browser, standalone=None):
    page = browser.new_page(viewport={"width": 390, "height": 810}, is_mobile=True,
                            has_touch=True, reduced_motion="reduce")
    errors = []
    seen = set()

    def respond(route):
        url = route.request.url
        name = urlsplit(url).path.rsplit("/", 1)[-1]
        if not standalone and url.startswith(ORIGIN) and name in MIME:
            seen.add(name)
            route.fulfill(path=ASSETS / name, content_type=MIME[name])
        else:
            errors.append("Unexpected resource " + url[:200])
            route.abort()

    page.route("**/*", respond)
    page.on("pageerror", lambda exc: errors.append(str(exc)))
    if standalone:
        page.set_content(Path(standalone).read_text(encoding="utf-8"))
    else:
        page.goto(ORIGIN + "index.html?theme=dark")
    node = page.locator
    node("body[data-ready]").wait_for()
    assert not errors, errors
    assert node("body").get_attribute("data-ready") == "1"
    assert node("#file-header").is_visible() == bool(standalone)
    assert seen == (set() if standalone else set(MIME))
    print("Loaded", "standalone HTML" if standalone else "Android assets", flush=True)

    def click(css):
        node(css).click()

    if not standalone:
        assert node("html.dark").count()
        node("canvas").tap(position={"x": 105, "y": 170})
        assert node("#selection").is_visible()
        print("Selected", node("#component-name").inner_text(), flush=True)
        click("#deselect")
        start = page.url
        page.mouse.move(140, 170)
        page.mouse.down()
        page.mouse.move(190, 200, steps=3)
        page.mouse.up()
        page.wait_for_timeout(250)
        assert page.url != start
        click("#resetView")
        assert page.url == start
        click("#spin")
        assert node("#spin").inner_text() == "Pause"
        page.wait_for_timeout(330)
        click("#spin")
        assert page.url != start
        click("#resetView")
        session = page.context.new_cdp_session(page)
        for kind, xs in [("touchStart", [145, 225]), ("touchMove", [120, 250]), ("touchEnd", [])]:
            session.send("Input.dispatchTouchEvent", {"type": kind,
                         "touchPoints": [{"x": x, "y": 170, "id": i} for i, x in enumerate(xs)]})
        page.wait_for_timeout(230)
        assert float(page.url.split("#")[1].split(",")[5]) > 1
        assert node("#selection").is_hidden()
        click("#resetView")
        print("Tap, drag, spin, pinch and reset passed", flush=True)
        click("[data-id=cell]")
        assert node("[data-mode=exploded]").get_attribute("aria-pressed") == "true"
        assert node("#component-name").inner_text() == "Battery cell"
        click("[data-id=switches]")
        assert node("#component-name").inner_text() == "Switches"
        assert node("[data-id=panel]").count() == 0
        click("#shark")
        assert node("[data-id=cell]").count() == 0
        click("[data-id=panel]")
        assert node("#component-name").inner_text() == "Control cover"
        click("[data-id=leds]")
        assert node("#component-name").inner_text() == "LEDs"
        click("[data-id=usb]")
        assert node("#component-name").inner_text() == "USB"
        click("[data-mode=closed]")
        assert node("[data-mode=closed]").get_attribute("aria-pressed") == "true"
        for i in [1, 2, 3, 4, 0]:
            choice = node("#choices button").nth(i)
            choice.click()
            assert choice.get_attribute("aria-pressed") == "true"
            assert node("[data-mode=closed]").is_disabled() == (i > 2)
            assert node("#antenna-name").inner_text() == choice.get_attribute("aria-label")
        print("Parts, cover and antennas passed", flush=True)

    click("#choices button:nth-child(4)")
    click("[data-mode=exploded]")
    click("#bigger")
    page.wait_for_timeout(240)
    if not standalone:
        saved = page.url
        page.reload()
        node('body[data-ready="1"]').wait_for()
        assert page.url == saved
        assert node("[data-mode=exploded]").get_attribute("aria-pressed") == "true"
    for width, height in [(320, 640), (412, 892), (800, 390), (1060, 740)]:
        page.set_viewport_size({"width": width, "height": height})
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    click("#defaults")
    assert node("#shark").get_attribute("aria-checked") == "true"
    assert node("#antenna-name").inner_text() == "Standard · LF + HF"
    assert not errors, errors
    page.close()


if __name__ == "__main__":
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=os.environ.get("CHROMIUM"),
            args=["--enable-unsafe-swiftshader", "--use-angle=swiftshader", "--disable-dev-shm-usage"])
        verify(browser)
        if len(sys.argv) > 1:
            verify(browser, sys.argv[1])
        browser.close()
    print("All browser checks passed.")
