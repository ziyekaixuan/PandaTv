"""Verify that clearing a TV search also cancels its pending results."""

import argparse
import datetime
import json
import os
from pathlib import Path
import time

import uiautomator2 as u2
import tv_runtime_helpers as h

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--label", default="search-state")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--queries", nargs="+", default=["刘德华", "西游记", "蜡笔小新"])
    args = parser.parse_args()
    h.SERIAL = args.serial
    os.environ["ADBUTILS_ADB_PATH"] = h.ADB
    d = u2.connect(args.serial)
    out = args.output or ROOT / ".tmp/e2e-evidence/tv-search-state" / args.label
    out.mkdir(parents=True, exist_ok=True)
    report = {"at": datetime.datetime.now(datetime.timezone.utc).isoformat(), "cases": [], "failures": []}
    report["version"] = h.run_adb("shell", "dumpsys", "package", "app.panda.tv").split("versionName=")[-1].splitlines()[0].strip()
    report["apkSha256"] = h.installed_apk_sha256()

    def state(name, capture=False):
        xml = d.dump_hierarchy(compressed=False)
        nodes = h.parse_nodes(xml)
        labels = h.texts(nodes)
        result = {"input": h.search_input(nodes), "movieGrid": bool(h.search_cards(nodes)),
                  "discovery": h.has_keypad(nodes) and "搜索建议" not in labels, "texts": labels}
        if capture:
            (out / f"{name}.xml").write_text(xml, encoding="utf-8")
            d.screenshot(str(out / f"{name}.png"))
        return result

    h.run_adb("shell", "am", "force-stop", "app.panda.tv")
    user_state = "/data/user/0/app.panda.tv/files/user-state.json"
    original = h.run_adb("shell", "cat", user_state)
    scratch = ROOT / ".tmp/tv-navigation"
    scratch.mkdir(parents=True, exist_ok=True)
    backup = scratch / "search-state-original.json"
    backup.write_text(original, encoding="utf-8")
    try:
        h.run_adb("shell", "am", "start", "-W", "-n", "app.panda.tv/.ui.MainActivity")
        h.wait_for(d, lambda ns: "播放" in h.texts(ns), timeout=30)
        h.focus_top_bar(d)
        h.move_focus_to_text(d, "搜索", max_steps=15)
        h.key("enter", wait=.6)
        h.wait_for(d, h.has_keypad, timeout=15)
        for idx, query in enumerate(args.queries):
            d(className="android.widget.EditText").set_text(query)
            h.focus_search_submit(d)
            # Leave the results page as soon as it opens, then clear the restored editor.
            h.key("enter", wait=0)
            h.wait_for(d, lambda ns: "修改搜索" in h.texts(ns), timeout=5, interval=.1)
            h.key("back", wait=.1)
            h.key("back", wait=.2)
            immediate = state(f"{idx + 1}-clear", capture=True)
            assert immediate["discovery"] and immediate["input"] == "", f"D-pad sequence did not clear the input: {immediate}"
            deadline = time.monotonic() + 12
            failed = None
            while time.monotonic() < deadline:
                time.sleep(.6)
                last = state("wait")
                if last["movieGrid"] or not last["discovery"] or last["input"] != "":
                    failed = last
                    break
            state(f"{idx + 1}-settled", capture=True)
            if failed:
                report["failures"].append({"query": query, "afterClear": failed})
                print(f"FAIL {query}: clearing the input was undone by pending search; {failed}", flush=True)
            else:
                report["cases"].append({"query": query, "passed": True, "observedSeconds": 12})
                print(f"PASS {query}: discovery stayed visible after clear", flush=True)
    except Exception as error:
        report["failures"].append({"error": str(error)})
        raise
    finally:
        h.run_adb("shell", "am", "force-stop", "app.panda.tv")
        remote = "/data/local/tmp/panda-tv-search-state.json"
        h.run_adb("push", str(backup), remote)
        h.run_adb("shell", "cp", remote, user_state)
        h.run_adb("shell", "rm", remote)
        report["userStateRestored"] = h.run_adb("shell", "cat", user_state) == original
        (out / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    assert report["userStateRestored"], "The complete pre-run user state was not restored"
    assert not report["failures"], f"{len(report['failures'])} canceled TV searches restored stale results"


if __name__ == "__main__":
    main()
