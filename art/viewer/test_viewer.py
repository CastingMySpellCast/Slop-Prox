"""Offline Chromium smoke test with Playwright. Pass an optional standalone HTML path."""
import base64
import os
from pathlib import Path
import sys
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright

ASSETS = Path(__file__).resolve().parents[2] / "app/src/main/assets/viewer"
ORIGIN = "https://appassets.androidplatform.net/viewer/"
MIME = {"index.html": "text/html", "reader.glb": "model/gltf-binary",
        "viewer.css": "text/css", "viewer.js": "text/javascript"}


def settled(page, element):
    """A picture of the element once it stops changing: a busy machine can put a frame up late."""
    last = element.screenshot()
    for _ in range(40):
        page.wait_for_timeout(300)
        shot = element.screenshot()
        if shot == last:
            break
        last = shot
    return last


def difference(page, first, second):
    """How far apart two screenshots are, for the message of a failed comparison."""
    return page.evaluate("""async pictures => {
        const [a, b] = await Promise.all(pictures.map(async text => {
            const bytes = Uint8Array.from(atob(text), c => c.charCodeAt(0));
            const bitmap = await createImageBitmap(new Blob([bytes], {type: 'image/png'}));
            const context = new OffscreenCanvas(bitmap.width, bitmap.height).getContext('2d');
            context.drawImage(bitmap, 0, 0);
            return context.getImageData(0, 0, bitmap.width, bitmap.height);
        }));
        if (a.width !== b.width || a.height !== b.height)
            return `sizes ${a.width}x${a.height} and ${b.width}x${b.height}`;
        let pixels = 0, largest = 0;
        for (let i = 0; i < a.data.length; i += 4) {
            const off = Math.max(...[0, 1, 2].map(n => Math.abs(a.data[i + n] - b.data[i + n])));
            if (off) pixels++;
            largest = Math.max(largest, off);
        }
        return `${pixels} of ${a.width * a.height} pixels differ, by up to ${largest}`;
    }""", [base64.b64encode(picture).decode() for picture in (first, second)])


def moved(page, before):
    """The camera is saved a moment after a gesture, later still on a busy machine."""
    page.wait_for_function("before => location.href !== before", arg=before)


def keyboard_labels_and_zoom(page):
    """The visible wording starts each name, and the keyboard never loses its place."""
    unnamed = page.evaluate("""() => [...document.querySelectorAll('button[aria-label]')]
        .map(el => [el.innerText.trim().split('\\n')[0], el.getAttribute('aria-label')])
        .filter(([seen, name]) => !name.startsWith(seen))""")
    assert not unnamed, unnamed
    for button in ["bigger", "smaller"]:
        page.locator("#" + button).focus()
        for _ in range(12):
            page.keyboard.press("Enter")
        assert page.evaluate("document.activeElement.id") == button, button + " lost focus at its limit"
        assert page.locator("#" + button).get_attribute("aria-disabled") == "true", button
    page.locator("#resetView").click()
    assert page.locator("#bigger").get_attribute("aria-disabled") == "false"
    page.locator("#model").focus()
    page.wait_for_timeout(200)
    before = page.url
    for modifier in ["ctrlKey", "altKey", "metaKey"]:
        for key in ["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "+", "=", "-", "Home"]:
            left_to_browser = page.evaluate("""([key, modifier]) => document.activeElement.dispatchEvent(
                new KeyboardEvent('keydown', {key, [modifier]: true, bubbles: true, cancelable: true}))""",
                                            [key, modifier])
            assert left_to_browser, (modifier, key)
    page.wait_for_timeout(200)
    assert page.url == before


def keyboard_stays_visible(page):
    """Tab through everything on short screens: the focused control must be on screen."""
    for width, height, font in [(640, 240, 16), (700, 230, 32), (640, 240, 32), (800, 390, 16)]:
        page.set_viewport_size({"width": width, "height": height})
        page.evaluate("n => document.documentElement.style.fontSize = n + 'px'", font)
        page.locator("#defaults").click()
        page.locator("[data-id=cell]").click()  # shows the deselect button too
        expected = page.evaluate("""() => [...document.querySelectorAll('button, canvas')]
            .filter(el => el.offsetWidth && !el.disabled).length""")
        for key in ["Tab", "Shift+Tab"]:
            page.evaluate("() => { document.activeElement.blur(); scrollTo(0, 0); }")
            # start the walk from the end it begins at
            page.locator("#smaller" if key == "Tab" else "#parts button:last-child").focus()
            visited = set()
            for _ in range(expected * 2):
                page.keyboard.press(key)
                page.wait_for_timeout(30)
                found = page.evaluate("""() => {
                    const el = document.activeElement;
                    if (el === document.body) return null;
                    const r = el.getBoundingClientRect();
                    return [el.id || el.dataset.id || el.dataset.mode || el.getAttribute('aria-label'),
                            Math.round(r.top), Math.round(r.bottom), innerHeight];
                }""")
                if not found:
                    continue
                name, top, bottom, screen = found
                visited.add(name)
                assert top >= 0 and bottom <= screen, (width, height, font, key, found)
            assert len(visited) == expected, (width, height, font, key, expected, sorted(visited))
    page.evaluate("document.documentElement.style.fontSize = ''")
    page.set_viewport_size({"width": 1060, "height": 740})
    page.wait_for_timeout(100)
    # where the whole panel fits, the model still follows the reader down the page
    assert page.locator(".view").evaluate("el => getComputedStyle(el).position") == "sticky"
    page.set_viewport_size({"width": 390, "height": 810})


def small_things(browser):
    """A finger that wobbles, a split screen, a screen reader and an old WebView."""
    for old in [False, True]:
        page = browser.new_page(viewport={"width": 390, "height": 810}, is_mobile=True,
                                has_touch=True, reduced_motion="reduce")
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        if old:  # WebView before 86
            page.add_init_script("delete Element.prototype.replaceChildren")
        page.route("**/*", lambda route: route.fulfill(
            path=ASSETS / urlsplit(route.request.url).path.rsplit("/", 1)[-1],
            content_type=MIME[urlsplit(route.request.url).path.rsplit("/", 1)[-1]]))
        page.goto(ORIGIN + "index.html")
        page.locator("body[data-ready]").wait_for()
        assert page.locator("body").get_attribute("data-ready") == "1", errors
        page.locator("#shark").click()
        page.locator("#shark").click()
        assert not errors, errors
        if not old:
            session = page.context.new_cdp_session(page)
            box = page.locator("#model").bounding_box()
            x, y = box["x"] + 105, box["y"] + 170
            for kind, points in [("touchStart", [(x, y)]), ("touchMove", [(x + 6, y + 2)]), ("touchEnd", [])]:
                session.send("Input.dispatchTouchEvent", {"type": kind,
                             "touchPoints": [{"x": a, "y": b, "id": 0} for a, b in points]})
            page.locator("#selection").wait_for(timeout=3000)
            page.locator("#spin").click()
            assert page.locator("#spin").inner_text() == "Pause"
            assert page.locator("#spin").get_attribute("aria-pressed") is None
            page.locator("#spin").click()
            page.set_viewport_size({"width": 390, "height": 400})  # split screen
            page.wait_for_timeout(200)
            height = page.locator("#stage").bounding_box()["height"]
            assert height <= 250, f"the stage takes {height} of 400, nothing is left to swipe on"
        page.close()


def verify(browser, standalone=None, failure=None):
    page = browser.new_page(viewport={"width": 390, "height": 810}, is_mobile=True,
                            has_touch=True, reduced_motion="reduce")
    errors = []
    seen = set()
    if failure == "webgl":
        page.add_init_script("""{
            const original = HTMLCanvasElement.prototype.getContext;
            HTMLCanvasElement.prototype.getContext = function(type, ...args) {
                return type === 'webgl2' ? null : original.call(this, type, ...args);
            };
        }""")

    def respond(route):
        url = route.request.url
        name = urlsplit(url).path.rsplit("/", 1)[-1]
        if not standalone and url.startswith(ORIGIN) and name in MIME:
            seen.add(name)
            if name == "reader.glb" and failure == "model":
                route.fulfill(status=404, body="Missing")
            else:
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
    if failure:
        assert node("body").get_attribute("data-ready") == "guide"
        assert node("#guide").is_visible() and node("#stage").is_hidden() and node("#modes").is_hidden()
        node("[data-id=cell]").click()
        assert "lithium" in node("#detail").inner_text()
        node("#shark").click()
        assert not node("[data-id=cell]").count()
        node("#choices button").nth(3).click()
        node("[data-id=accessory]").click()
        assert "larger loop" in node("#detail").inner_text()
        if failure == "model":
            failure = None  # serve the asset on the next request
            node("#retry").click()
            node('body[data-ready="1"]').wait_for()
            assert node("#shark").get_attribute("aria-checked") == "false"
            assert node("#component-name").inner_text() == "Long · HF"
        assert not errors, errors
        page.close()
        return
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
        assert node("#model:focus").count()
        start = page.url
        page.mouse.move(140, 170)
        page.mouse.down()
        page.mouse.move(190, 200, steps=3)
        page.mouse.up()
        moved(page, start)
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
        page.wait_for_function("() => Number(location.hash.split(',')[5]) > 1")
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
            assert node("#antenna-name").inner_text() in choice.get_attribute("aria-label")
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
    click("#defaults")
    if not standalone:
        node("#model").focus()
        for key in ["ArrowLeft", "ArrowUp", "+", "-"]:
            before = page.url
            page.keyboard.press(key)
            moved(page, before)
        page.keyboard.press("Home")
        page.wait_for_function("() => location.hash.split(',').slice(3, 6).join() === '3.4416,0.7700,1.000'")
    node("[data-id=cell]").focus()
    page.keyboard.press("Enter")
    assert node("[data-id=cell]:focus").count()
    assert node("[data-id=cell]").evaluate("""el => {
        const r = el.getBoundingClientRect();
        return r.top >= 0 && r.bottom <= innerHeight;
    }""")
    for width, height, font in [(320, 640, 16), (320, 640, 32), (600, 320, 16),
                                (690, 390, 24), (412, 892, 16), (800, 390, 16), (1060, 740, 16)]:
        page.set_viewport_size({"width": width, "height": height})
        page.evaluate("n => document.documentElement.style.fontSize = n + 'px'", font)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert page.evaluate("""() => [...document.querySelectorAll('button')].every(el =>
            !el.offsetWidth || (el.offsetWidth >= 48 && el.offsetHeight >= 48 &&
                el.scrollWidth <= el.clientWidth + 1 && el.scrollHeight <= el.clientHeight + 1))"""), (width, font)
        assert page.evaluate("""() => {
            const box = id => document.getElementById(id).getBoundingClientRect();
            return box('deselect').right < box('zoom').left &&
                (!box('file-header').height || box('file-header').bottom <= box('stage').top);
        }"""), (width, font)
    if not standalone:
        # Drop and restore the real WebGL context without reloading the document.
        node("#model").focus()
        lit = settled(page, node("#model"))
        page.evaluate("""() => {
            window.contextTest = document.querySelector('canvas').getContext('webgl2').getExtension('WEBGL_lose_context');
            window.contextTest.loseContext();
        }""")
        node("#guide").wait_for()
        assert node("#retry:focus").count()
        page.evaluate("window.contextTest.restoreContext()")
        node('body[data-ready="1"]').wait_for()
        for _ in range(40):
            page.wait_for_timeout(300)
            restored = node("#model").screenshot()
            if restored == lit:
                break
        assert restored == lit, "Restored model is lit differently: " + difference(page, lit, restored)
        page.evaluate("window.contextTest.loseContext()")
        node("#guide").wait_for()
        assert "lithium" in node("#detail").inner_text()
        node("[data-id=usb]").click()
        page.evaluate("window.contextTest.restoreContext()")
        node('body[data-ready="1"]').wait_for()
        assert node("#component-name").inner_text() == "USB"
        assert node("#guide").is_hidden()
        assert page.evaluate("""() => {
            const gl = document.querySelector('canvas').getContext('webgl2');
            return !gl.isContextLost() && gl.getError() === gl.NO_ERROR;
        }""")
        print("Keyboard focus, large text, narrow layouts and WebGL recovery passed", flush=True)
    click("#defaults")
    keyboard_labels_and_zoom(page)
    print("Labels, zoom limits and browser shortcuts passed", flush=True)
    keyboard_stays_visible(page)
    print("Focused controls stay on short screens", flush=True)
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
        verify(browser, failure="webgl")
        verify(browser, failure="model")
        print("Offline parts guide and retry passed", flush=True)
        small_things(browser)
        print("Wobbly taps, split screen, spin name and old WebView passed", flush=True)
        if len(sys.argv) > 1:
            verify(browser, sys.argv[1])
        browser.close()
    print("All browser checks passed.")
