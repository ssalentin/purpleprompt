import { loadConfig } from "./config.js";
import { gateway } from "./server.js";

process.umask(0o077);
const config = loadConfig();
const server = gateway(config);
server.listen(config.port, "127.0.0.1", () => {
  console.log("T3 Talk listening on loopback", config.port, config.live.mode, config.mcp.access);
});
for (const name of ["SIGINT", "SIGTERM"]) process.on(name, () => {
  server.close();
  setTimeout(() => server.closeAllConnections(), 5000).unref();
});
