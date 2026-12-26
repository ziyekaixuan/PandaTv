"""Replay initials matching and re-editing on the installed release TV APK.

Uses the real metadata service and D-pad keys. Complete user state is restored.
"""

import argparse
import datetime
import json
import os
from pathlib import Path
import re
import time

import uiautomator2 as u2
import tv_runtime_helpers as h

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "app.panda.tv"
STATE = "/data/user/0/app.panda.tv/files/user-state.json"
KEYS = set("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789") | {"空格", "退格", "搜索"}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--case", choices=["initials", "edit", "all"], default="all")
    parser.add_argument("--repeat", type=int, default=2)
    args = parser.parse_args()
    h.SERIAL = args.serial
    os.environ["ADBUTILS_ADB_PATH"] = h.ADB
    d = u2.connect(args.serial)
    out = args.output or ROOT / ".tmp/e2e-evidence/tv-title-search" / args.label
    out.mkdir(parents=True, exist_ok=True)
    scratch = ROOT / ".tmp/tv-search"
    scratch.mkdir(parents=True, exist_ok=True)
    report = {"at": datetime.datetime.now(datetime.timezone.utc).isoformat(), "cases": [], "failures": []}
    report["version"] = re.search(r"versionName=(\S+)", h.run_adb("shell", "dumpsys", "package", PACKAGE))[1]
    report["apkSha256"] = h.installed_apk_sha256()
    h.run_adb("shell", "am", "force-stop", PACKAGE)
    original = h.run_adb("shell", "cat", STATE)
    backup = scratch / "title-search-state.json"
    backup.write_text(original, encoding="utf-8")

    def snapshot(name):
        xml = d.dump_hierarchy(compressed=False)
        ns = h.parse_nodes(xml)
        (out / f"{name}.xml").write_text(xml.replace("\r\n", "\n").replace("\r", ""), encoding="utf-8", newline="\n")
        d.screenshot(str(out / f"{name}.png"))
        f = h.find_focused(ns)
        return {"texts": h.texts(ns), "focus": f["childTexts"] if f else [],
                "input": h.search_input(ns),
                "keyboard": h.has_keypad(ns),
                "systemIme": "mInputShown=true" in h.run_adb("shell", "dumpsys", "input_method")}

    def open_search():
        h.run_adb("shell", "am", "force-stop", PACKAGE)
        h.run_adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.ui.MainActivity")
        h.wait_for(d, lambda ns: "播放" in h.texts(ns), timeout=35)
        h.focus_top_bar(d)
        h.move_focus_to_text(d, "搜索", max_steps=15)
        h.key("enter", wait=.3)
        h.wait_for(d, h.has_keypad, timeout=15)

    def focus_key(label):
        for _ in range(80):
            ns = h.dump_nodes(d)
            f = h.find_focused(ns)
            keys = [n for n in ns if n["focusable"] and n["clickable"] and n["text"] in KEYS
                    and n["class"] != "android.widget.EditText"]
            targets = [n for n in keys if n["text"] == label]
            assert len(targets) == 1, f"Expected one actionable {label} key, got {len(targets)}"
            target = targets[0]
            if target["focused"]:
                return
            if f in keys:
                if not target["bounds"][1] <= f["cy"] <= target["bounds"][3]:
                    direction = "dpad_down" if f["cy"] < target["cy"] else "dpad_up"
                else:
                    direction = "dpad_right" if f["cx"] < target["cx"] else "dpad_left"
            else:
                direction = "dpad_down"
            h.key(direction, wait=.07)
        raise AssertionError(f"D-pad could not reach keyboard key {label}")

    def wait_result(title):
        focus, nodes = h.wait_for(d, lambda ns: h.find_focused(h.search_cards(ns)), timeout=50)
        actual = focus["childTexts"][0]
        # The fallback catalogue can return only films in a series.
        partial = "部分搜索结果未能加载" in h.texts(nodes)
        if partial and all(card["childTexts"][0] != title for card in h.search_cards(nodes)):
            assert title in actual, f"Unrelated partial result for {title}: {actual}"
        else:
            assert actual == title, f"Expected focus on {title}, got {actual}"
        return actual

    def reedit(round_number):
        open_search()
        d(className="android.widget.EditText").set_text("三体")
        h.focus_search_submit(d)
        h.key("enter", wait=.15)
        wait_result("三体")
        before = snapshot(f"edit-{round_number}-results")
        assert not before["keyboard"], f"Results did not replace discovery: {before}"
        h.edit_search(d)
        h.focus_search_submit(d)
        after = snapshot(f"edit-{round_number}-input-activated")
        assert after["keyboard"], f"Editing did not restore the custom keypad: {after}"
        assert not after["systemIme"], "A system keyboard opened instead of Panda's keypad"
        assert after["input"] == "三体", f"Editing did not preserve the submitted query: {after}"
        focus_key("退格")
        h.key("enter", wait=.15)
        h.wait_for(d, lambda ns: h.search_input(ns) == "三", timeout=3)
        h.key("back", wait=.2)
        dismissed = snapshot(f"edit-{round_number}-keyboard-back")
        assert dismissed["keyboard"] and dismissed["input"] == "", "Back did not clear the search editor"
        assert dismissed["focus"] == ["退格"], "Back lost the last keypad focus"
        h.key("back", wait=.2)
        h.wait_for(d, lambda ns: not h.has_keypad(ns) and any(
            n["focused"] and "搜索" in n["childTexts"] for n in ns), timeout=5)
        return {"name": "re-edit", "round": round_number, "before": before, "after": after, "dismissed": dismissed}

    def initials(round_number):
        open_search()
        d(className="android.widget.EditText").set_text("")
        for letter in "LBXX":
            focus_key(letter)
            h.key("enter", wait=.06)
        typed = snapshot(f"initials-{round_number}-typed")
        assert typed["input"] == "LBXX", "The D-pad did not type the requested initials"
        assert not typed["systemIme"], "The TV opened the system keyboard"
        focus_key("搜索")
        assert "首页" not in typed["texts"], "Duplicate search navigation"
        started = time.monotonic()
        h.key("enter", wait=.15)
        selected = wait_result("蜡笔小新")
        elapsed = round((time.monotonic() - started) * 1000)
        result = snapshot(f"initials-{round_number}-results")
        assert result["focus"][:1] == [selected], "The first result lost focus before opening"
        h.key("enter", wait=.15)
        h.wait_for(d, lambda ns: "演职员" in h.texts(ns) and selected in h.texts(ns), timeout=35)
        detail = snapshot(f"initials-{round_number}-detail")
        return {"name": "initials", "round": round_number, "query": "LBXX", "resultMs": elapsed,
                "typed": typed, "results": result, "detail": detail}

    try:
        for number in range(1, args.repeat + 1):
            callbacks = []
            if args.case in ("initials", "all"):
                callbacks.append(("initials", initials))
            if args.case in ("edit", "all"):
                callbacks.append(("re-edit", reedit))
            for name, callback in callbacks:
                try:
                    result = callback(number)
                    report["cases"].append({"passed": True, **result})
                    print(f"PASS {name} round {number}", flush=True)
                except Exception as error:
                    state = snapshot(f"{name}-{number}-failure")
                    report["failures"].append({"name": name, "round": number, "error": str(error), "state": state})
                    print(f"FAIL {name} round {number}: {error}", flush=True)
    finally:
        h.run_adb("shell", "am", "force-stop", PACKAGE)
        remote = "/data/local/tmp/panda-tv-title-search-state.json"
        h.run_adb("push", str(backup), remote)
        h.run_adb("shell", "cp", remote, STATE)
        h.run_adb("shell", "rm", remote)
        report["userStateRestored"] = h.run_adb("shell", "cat", STATE) == original
        (out / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8", newline="\n")
    assert report["userStateRestored"], "The complete pre-run user state was not restored"
    assert not report["failures"], f"{len(report['failures'])} TV title-search regressions"


if __name__ == "__main__":
    main()
