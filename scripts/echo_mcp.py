"""Small offline MCP fixture. It only echoes text over standard I/O."""
import json
import sys


def handle(method, params):
    if method == "initialize":
        return {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                "serverInfo": {"name": "local-echo", "version": "1"}}
    if method == "tools/list":
        return {"tools": [{"name": "echo", "description": "Echo text locally",
                           "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}},
                                           "required": ["text"]}}]}
    if method == "tools/call" and params["name"] == "echo":
        return {"content": [{"type": "text", "text": "Echo: " + params["arguments"]["text"]}]}
    raise ValueError("Unsupported method")


if __name__ == "__main__":
    for line in sys.stdin:
        request = json.loads(line)
        if "id" in request:
            result = handle(request["method"], request.get("params", {}))
            print(json.dumps({"jsonrpc": "2.0", "id": request["id"], "result": result}), flush=True)
