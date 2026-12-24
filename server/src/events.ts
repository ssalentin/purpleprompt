/** Optional T3 milestone stream. The ordinary MCP tools keep their negotiated session
 * and protocol. A milestone is only a wake-up hint: always read the authoritative run. */
export type Milestone = "thread.run_settled" | "thread.needs_input";
export type Wake = "settled" | "input" | "gap" | "unsupported" | "timeout";

export async function listen(
  url: string, token: string, name: Milestone, threadId: string, runId: string | undefined,
  signal: AbortSignal, active: () => void, request = fetch,
): Promise<Wake> {
  const version = "2026-07-28";
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  let announced = false;
  const cancel = () => { void reader?.cancel().catch(() => undefined); };
  try {
    signal.throwIfAborted();
    const res = await request(url, {
      method: "POST", redirect: "error", signal,
      headers: {
        "Content-Type": "application/json", Accept: "application/json, text/event-stream",
        Authorization: "Bearer " + token, "Mcp-Method": "events/stream", "Mcp-Name": name,
        "MCP-Protocol-Version": version,
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "events/stream", params: {
        _meta: {
          "io.modelcontextprotocol/protocolVersion": version,
          "io.modelcontextprotocol/clientCapabilities": {},
          "io.modelcontextprotocol/clientInfo": { name: "purpleprompt", version: "0.10.1" },
        },
        // The requested thread can itself be a subagent. Only the exact id wakes the observer.
        name, arguments: { threadIds: [threadId], includeSubagentChildren: true },
      } }),
    });
    reader = res.body?.getReader();
    signal.throwIfAborted();
    signal.addEventListener("abort", cancel, { once: true });
    if (!reader || !res.ok || !/^text\/event-stream\s*(?:;|$)/i.test(res.headers.get("content-type") ?? "")) return "unsupported";
    const decode = new TextDecoder("utf-8", {fatal:true});
    let buffer = "", bytes = 0;
    while (!signal.aborted) {
      const part = await reader.read();
      if (part.done) break;
      bytes += part.value.length;
      if (bytes > 256 * 1024) return "gap";
      buffer += decode.decode(part.value, {stream:true});
      const frames = buffer.split(/\r?\n\r?\n/);
      buffer = frames.pop()!;
      for (const frame of frames) {
        const payload = frame.split(/\r?\n/).filter(f => f.startsWith("data:"))
          .map(f => f.slice(5).trimStart()).join("\n");
        if (!payload) continue;
        const message = JSON.parse(payload);
        if (message?.jsonrpc !== "2.0" || message.error || message.id != null) return "unsupported";
        const params = message.params;
        if (message.method === "notifications/events/active") {
          if (params?.truncated || announced) return "gap";
          announced = true;
          active();
        } else if (message.method === "notifications/events/event") {
          const data = params?.data;
          if (!announced || params?.name !== name || data?.threadId !== threadId) continue;
          if (name === "thread.needs_input") return "input";
          if (!runId || data.runId === runId) return "settled";
        } else if (message.method !== "notifications/events/heartbeat") return "unsupported";
      }
    }
  } catch {
    // Don't expose the provider's body or headers. The caller has a tools-only fallback.
  } finally {
    signal.removeEventListener("abort", cancel);
    cancel();
  }
  return signal.aborted ? "timeout" : announced ? "gap" : "unsupported";
}
