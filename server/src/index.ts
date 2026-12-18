import { loadConfig } from "./config.js";
import { createLiveRuntime } from "./live.js";
import { mkdirSync } from "node:fs";
import { McpClient } from "./mcp.js";
import { T3, AutoSettler } from "./t3.js";
import { gateway } from "./server.js";

process.umask(0o077);
const config = loadConfig();
const runtime = createLiveRuntime(config.live, process.env.TALK_PREWARM !== "0");
mkdirSync(config.stateDir, { recursive: true, mode: 0o700 });
const transport = new McpClient(config.mcp);
const settler = new AutoSettler(transport, {
  stateDir: config.stateDir, maxWaitMs: 24 * 3600_000, maxDelayMs: 30_000, maxErrors: 10,
});
const t3 = new T3(transport, config, settler);
const server = gateway(config, t3, runtime.call);
server.once("close", () => settler.stop());
server.once("close", runtime.close);
server.listen(config.port, "127.0.0.1", () => {
  void t3.catalog().catch(() => undefined);
  console.log("Purple Prompt listening on loopback", config.port, config.live.mode, config.mcp.access);
});
for (const name of ["SIGINT", "SIGTERM"]) process.on(name, () => {
  runtime.close();
  server.close();
  setTimeout(() => server.closeAllConnections(), 5000).unref();
});
