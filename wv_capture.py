#!/usr/bin/env python3
# Hidden-page capture for the JVM plugin tester (webview_capture parity).
#
# argv: <url> <json>
#   json: {click, waitFor, settleMs, expect, probe, capture, timeoutMs,
#          headers, probeJs}
#   probeJs is WebviewScripts.PROBE sent by the Kotlin host (one source of
#   truth); without it a minimal built-in probe is injected so the script
#   stays runnable standalone.
# stdout: one JSON object {html, finalUrl, requests[], localStorage, probeJson}
# stderr + exit 1 on any failure.
import json
import sys
import time

BRAVE_PATH = "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"

HTML_JS = "document.documentElement.outerHTML"
LOCAL_STORAGE_JS = "JSON.stringify(Object.assign({}, localStorage))"
PROBE_JSON_JS = "JSON.stringify(window.__miruProbe||null)"

# Standalone fallback only: wraps fetch/XHR and scans the DOM at load, same
# shape (__miruProbe.{fetch,xhr,dom,perf,blob,sw}) as WebviewScripts.PROBE.
# shortcut: no service-worker disable/blob tracking, host always passes the
# real PROBE; upgrade only if standalone runs need those signals.
FALLBACK_PROBE = """
(function(){
  if (window.__miruProbe) return;
  var P = window.__miruProbe = {fetch:[],xhr:[],dom:[],perf:[],blob:[],sw:null};
  var of = window.fetch;
  if (of) {
    window.fetch = function(input, init){
      var url = (typeof input === 'string') ? input : (input && input.url) || '';
      var p = of.apply(this, arguments);
      try {
        p.then(function(r){
          try { r.clone().text().then(function(t){
            if (P.fetch.length < 50) P.fetch.push({url:url,status:r.status,body:String(t).slice(0,20000)});
          }); } catch(e){}
        });
      } catch(e){}
      return p;
    };
  }
  var oo = XMLHttpRequest.prototype.open;
  var os = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(m, u){ this.__m = m; this.__u = u; return oo.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function(){
    var x = this;
    x.addEventListener('load', function(){
      try { var t = x.responseText; if (typeof t === 'string' && P.xhr.length < 50)
        P.xhr.push({url:x.__u,method:x.__m,status:x.status,body:t.slice(0,20000)}); } catch(e){}
    });
    return os.apply(this, arguments);
  };
  function scan(){
    try {
      var out = [];
      document.querySelectorAll('video,source,audio,iframe').forEach(function(e){
        var s = e.src || e.currentSrc || '';
        if (s) out.push({tag:e.tagName.toLowerCase(), src:s, type:e.type || ''});
      });
      P.dom = out;
    } catch(e){}
    try {
      P.perf = performance.getEntriesByType('resource').map(function(e){
        return {name:e.name, initiatorType:e.initiatorType};
      });
    } catch(e){}
  }
  window.addEventListener('load', scan);
  setTimeout(scan, 1500);
})();
""".strip()


def remaining(deadline):
    return max(0.0, deadline - time.time())


def js(page, script, as_expr=True):
    return page.run_js(script, as_expr=as_expr, timeout=10)


def safe_js(page, script):
    try:
        return js(page, script)
    except Exception:
        return None


def selector_present(page, selector):
    try:
        return js(page, "(function(){return document.querySelector(%s)?'1':'0';})()"
                  % json.dumps(selector)) == '1'
    except Exception:
        return False


def wait_for_selector(page, selector, deadline):
    while remaining(deadline) > 0:
        if selector_present(page, selector):
            return True
        time.sleep(0.2)
    return False


def click_element(page, selector):
    try:
        ele = page.ele(f'css:{selector}', timeout=2)
        if ele:
            ele.click(by_js=False)
            return True
    except Exception:
        pass
    # A covered/offscreen element makes the real click raise: fall back to the
    # page-side click (untrusted activation, but better than nothing).
    try:
        return bool(js(page, "(function(){var e=document.querySelector(%s);"
                            "if(!e)return false;e.click();return true;})()"
                            % json.dumps(selector)))
    except Exception:
        return False


def capture(url, opts):
    from DrissionPage import ChromiumPage, ChromiumOptions

    timeout_ms = int(opts.get("timeoutMs") or 30000)
    deadline = time.time() + timeout_ms / 1000.0
    settle = max(0, min(int(opts.get("settleMs") or 0), 15000)) / 1000.0
    click = opts.get("click") or None
    clicks = opts.get("clicks") or []
    wait_for = opts.get("waitFor") or None
    expect = opts.get("expect") or None
    probe = bool(opts.get("probe"))
    want_requests = opts.get("capture", True) is not False
    headers = opts.get("headers") or {}
    probe_js = opts.get("probeJs") or FALLBACK_PROBE

    co = ChromiumOptions()
    # Fresh port + temp profile: never attach to a leftover browser and never
    # inherit the developer's Brave session (its restored tabs would pollute
    # the capture).
    co.auto_port()
    co.set_browser_path(BRAVE_PATH)
    co.set_argument("--no-first-run")
    co.set_argument("--no-default-browser-check")
    co.set_argument("--autoplay-policy=no-user-gesture-required")

    page = ChromiumPage(co)
    try:
        requests = []

        # Probe must wrap fetch/XHR BEFORE the player script runs.
        if probe:
            page.add_init_js(probe_js)

        if want_requests:
            main_frame = page.run_cdp("Page.getFrameTree")["frameTree"]["frame"]["id"]

            def on_request(**kw):
                req = kw.get("request") or {}
                requests.append({
                    "url": req.get("url", ""),
                    "method": req.get("method", "GET"),
                    "resourceType": kw.get("type") or "",
                    "headers": req.get("headers") or {},
                    # Redirect hops re-send the same document; only the final
                    # one is the main frame response.
                    "_doc": kw.get("type") == "Document" and kw.get("frameId") == main_frame,
                })

            # Listen before navigation: early manifest/XHR requests are the
            # whole point (a player fetches its config before first paint).
            page.driver.run("Network.enable")
            page.driver.set_callback("Network.requestWillBeSent", on_request)

        if headers:
            page.set.headers(headers)
        page.get(url, timeout=max(5, int(remaining(deadline))))
        if headers:
            page.set.headers({})

        if wait_for:
            wait_for_selector(page, wait_for, deadline)

        step_bounds = []
        if clicks:
            for selector in clicks[:3]:
                start_index = len(requests)
                before = page.url
                click_element(page, selector)
                # At most 8s for a new document, however much budget is left.
                doc_end = time.time() + min(8.0, remaining(deadline))
                while time.time() < doc_end and page.url == before:
                    time.sleep(0.25)
                try:
                    page.wait.doc_loaded(timeout=max(1, int(remaining(deadline))))
                except Exception:
                    pass
                if settle:
                    time.sleep(min(settle, remaining(deadline)))
                step_bounds.append((start_index, len(requests)))
        elif click:
            before = page.url
            click_element(page, click)
            doc_end = time.time() + min(8.0, remaining(deadline))
            while time.time() < doc_end and page.url == before:
                time.sleep(0.25)
            try:
                page.wait.doc_loaded(timeout=max(1, int(remaining(deadline))))
            except Exception:
                pass
            if settle:
                time.sleep(min(settle, remaining(deadline)))
        elif settle:
            time.sleep(min(settle, remaining(deadline)))

        expect_ok = True
        if expect:
            expect_ok = False
            while remaining(deadline) > 0:
                html = safe_js(page, HTML_JS) or ""
                if expect in html or expect in page.url:
                    expect_ok = True
                    break
                time.sleep(0.3)

        html = safe_js(page, HTML_JS)
        # webview_fetch (capture=false) is the Android `run()` contract: a
        # non-blank expect that never matched means nil, not the pre-click page.
        # The capture lane deliberately keeps the DOM.
        if expect and not expect_ok and not want_requests:
            html = None
        final_url = page.url
        try:
            storage = json.loads(safe_js(page, LOCAL_STORAGE_JS) or "{}")
        except Exception:
            storage = {}
        probe_json = safe_js(page, PROBE_JSON_JS) if probe else None

        main_idx = None
        for i, request in enumerate(requests):
            request["isMainFrame"] = False
            if request.pop("_doc", False):
                main_idx = i
        if main_idx is not None:
            requests[main_idx]["isMainFrame"] = True

        result = {
            "html": html,
            "finalUrl": final_url,
            "requests": requests,
            "localStorage": storage if isinstance(storage, dict) else {},
            "probeJson": probe_json,
        }
        if step_bounds:
            # Delta per click; the caller sniffs media from each slice.
            result["steps"] = [
                {"requests": requests[start:end]}
                for start, end in step_bounds
            ]
        return result
    finally:
        page.quit()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(json.dumps({"error": "usage: wv_capture.py <url> [json]"}), file=sys.stderr)
        sys.exit(1)
    target = sys.argv[1]
    options = {}
    if len(sys.argv) > 2 and sys.argv[2].strip():
        try:
            options = json.loads(sys.argv[2])
        except Exception as e:
            print(json.dumps({"error": f"bad json argument: {e}"}), file=sys.stderr)
            sys.exit(1)

    try:
        print(json.dumps(capture(target, options)))
    except Exception as e:
        print(json.dumps({"error": str(e)}), file=sys.stderr)
        sys.exit(1)
