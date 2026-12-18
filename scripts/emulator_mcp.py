"""Loopback-only MCP fixture for the throw-away Android 15 runner. No production resources."""
import base64
import hashlib
import secrets
from urllib.parse import urlencode, urlsplit

from aiohttp import web


def mount(app, counts):
    reg = {}
    codes = {}
    tokens = set()
    supported = ["t3_project_list", "orchestrator_capabilities", "t3_thread_list", "t3_thread_read",
                 "t3_thread_wait", "t3_thread_send", "t3_thread_launch", "t3_thread_interrupt",
                 "t3_thread_organize", "t3_pending_request", "t3_thread_search"]
    for key in ["approved", "directCatalog", "greeting", "listening", "spoken", "farewell", "directReads",
                "directWrites", "directRevoke", "directToken"]:
        counts[key] = 0

    def origin(req):
        if req.host != "127.0.0.1:19131":
            raise web.HTTPBadRequest()
        return "http://" + req.host

    async def record(req):
        key = req.match_info["event"]
        if key not in {"approved", "greeting", "listening", "spoken", "farewell"}:
            raise web.HTTPBadRequest()
        counts[key] += 1
        return web.json_response({})

    async def resource(req):
        base = origin(req)
        return web.json_response({"resource": base + "/mcp", "authorization_servers": [base],
                                  "scopes_supported": ["orchestration:read", "orchestration:operate"],
                                  "bearer_methods_supported": ["header"]})

    async def issuer(req):
        base = origin(req)
        return web.json_response({
            "issuer": base, "authorization_endpoint": base + "/oauth/mcp/authorize",
            "registration_endpoint": base + "/oauth/mcp/register", "token_endpoint": base + "/oauth/mcp/token",
            "revocation_endpoint": base + "/oauth/mcp/revoke", "response_types_supported": ["code"],
            "grant_types_supported": ["authorization_code"], "code_challenge_methods_supported": ["S256"],
            "token_endpoint_auth_methods_supported": ["none"], "authorization_response_iss_parameter_supported": True,
        })

    async def register(req):
        body = await req.json()
        redirect = body["redirect_uris"][0]
        dest = urlsplit(redirect)
        if dest.scheme != "http" or dest.hostname != "127.0.0.1" or not dest.path.startswith("/callback/") or \
                dest.username or dest.password or dest.fragment or dest.query or not dest.port or dest.port < 1024:
            raise web.HTTPBadRequest()
        client = secrets.token_urlsafe(24)
        reg[client] = redirect
        return web.json_response({"client_id": client, "client_name": "Purple Prompt", "redirect_uris": [redirect],
                                  "grant_types": ["authorization_code"], "response_types": ["code"],
                                  "token_endpoint_auth_method": "none"}, status=201)

    async def approve(req):
        q = req.query
        base = origin(req)
        if reg.get(q["client_id"]) != q["redirect_uri"] or q.get("code_challenge_method") != "S256" or \
                q["resource"] != base + "/mcp":
            raise web.HTTPBadRequest()
        code = secrets.token_urlsafe(32)
        codes[code] = (q["client_id"], q["redirect_uri"], q["code_challenge"])
        return web.Response(status=302, headers={"Location": q["redirect_uri"] + "?" + urlencode(
            {"state": q["state"], "code": code, "iss": base})})

    async def exchange(req):
        form = await req.post()
        issued = codes.pop(form.get("code"), None)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(form["code_verifier"].encode()).digest()).decode().strip("=")
        if not issued or issued != (form["client_id"], form["redirect_uri"], challenge) or \
                form["resource"] != origin(req) + "/mcp" or form["grant_type"] != "authorization_code":
            raise web.HTTPBadRequest()
        token = secrets.token_urlsafe(32)
        tokens.add(token)
        counts["directToken"] += 1
        return web.json_response({"token_type": "Bearer", "access_token": token, "expires_in": 3600,
                                  "scope": "orchestration:read orchestration:operate"})

    async def revoke(req):
        token = (await req.post()).get("token")
        if token in tokens:
            tokens.remove(token)
            counts["directRevoke"] += 1
        return web.json_response({})

    async def mcp(req):
        auth = req.headers.get("Authorization", "")
        if not auth.startswith("Bearer ") or auth[7:] not in tokens:
            raise web.HTTPUnauthorized()
        body = await req.json()
        method = body["method"]
        headers = {"Cache-Control": "no-store"}
        if method == "notifications/initialized":
            return web.Response(status=202)
        if method == "initialize":
            headers["Mcp-Session-Id"] = "test-session"
            data = {"protocolVersion": body["params"]["protocolVersion"], "capabilities": {"tools": {}},
                    "serverInfo": {"name": "T3 fixture", "version": "1.0"}}
        elif method == "tools/list":
            data = {"tools": [{"name": t, "description": t, "inputSchema": {"type": "object"}} for t in supported]}
        elif method == "tools/call":
            name = body["params"]["name"]
            if name == "t3_project_list":
                counts["directCatalog"] += 1
                result = {"projects": [{"id": "p", "title": "Telescopes"}], "nextCursor": None}
            elif name == "orchestrator_capabilities":
                result = {"providers": [], "runtimeMode": "auto"}
            elif name == "t3_thread_list":
                counts["directReads"] += 1
                result = {"threads": [{"threadId": "thread1", "projectId": "p", "title": "Build telescope",
                                       "status": "running", "pendingRequestCount": 0, "settled": False}],
                          "nextCursor": None, "total": 1}
            else:
                counts["directWrites"] += 1
                raise web.HTTPBadRequest()
            data = {"structuredContent": result, "content": [], "isError": False}
        else:
            raise web.HTTPBadRequest()
        return web.json_response({"jsonrpc": "2.0", "id": body["id"], "result": data}, headers=headers)

    app.add_routes([
        web.get("/fixture/{event}", record),
        web.get("/.well-known/oauth-protected-resource/mcp", resource),
        web.get("/.well-known/oauth-authorization-server", issuer),
        web.post("/oauth/mcp/register", register), web.get("/oauth/mcp/authorize", approve),
        web.post("/oauth/mcp/token", exchange), web.post("/oauth/mcp/revoke", revoke),
        web.post("/mcp", mcp),
    ])
