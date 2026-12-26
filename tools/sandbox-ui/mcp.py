"""Calls one tool of the MCP server of an IDE, as an agent would: mcp.py <port> <project path> <tool> <JSON arguments>; the tool `list` prints the definition of the tool named instead of the arguments."""
import json, sys, time, urllib.request
port, project, tool, args = sys.argv[1:5]
url = f"http://127.0.0.1:{port}/stream"; sid = None
def post(body):
    global sid
    h = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", "IJ_MCP_SERVER_PROJECT_PATH": project}
    if sid: h["Mcp-Session-Id"] = sid
    with urllib.request.urlopen(urllib.request.Request(url, json.dumps(body).encode(), h), timeout=70) as r:
        sid = r.headers.get("Mcp-Session-Id") or sid
        if "event-stream" not in (r.headers.get("Content-Type") or ""):
            t = r.read().decode(); return json.loads(t) if t.strip() else None
        for line in r:
            if line.startswith(b"data:") and line[5:].strip():
                m = json.loads(line[5:])
                if m.get("id") == body.get("id"): return m
post({"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"check","version":"1"}}})
post({"jsonrpc":"2.0","method":"notifications/initialized"})
t = time.time()
if tool == "list": r = post({"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}); print([x for x in r["result"]["tools"] if x["name"] == args])
else:
    a = json.loads(args); a["projectPath"] = project
    r = post({"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":tool,"arguments":a}})
    res = r.get("result", r); print(f"{time.time()-t:.1f}s", "ERROR" if res.get("isError") else "ok", *(c.get("text") for c in res.get("content", [res])))
