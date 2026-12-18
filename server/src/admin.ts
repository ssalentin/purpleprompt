import { loadConfig } from "./config.js";
import { Devices, pairingLink } from "./devices.js";

process.umask(0o077);
const config = loadConfig();
const store = new Devices(config.stateDir);
const [cmd, id] = process.argv.slice(2);
switch (cmd) {
  case "pair": {
    const code = store.issue();
    console.log("One use · expires in 10 minutes · open on your phone");
    console.log(pairingLink(config.baseUrl, code));
    console.log("Or paste in Purple Prompt");
    console.log(config.baseUrl + "/#pair=" + code);
    break;
  }
  case "devices":
    for (const d of store.list()) console.log(d.id, JSON.stringify(d.name), new Date(d.created).toISOString());
    break;
  case "reopen-handset":
    store.reopenHandset();
    console.log("First-device setup reopened for the trusted handset");
    break;
  case "revoke":
    if (!id || !store.revoke(id)) { console.error("Unknown device"); process.exitCode = 1; }
    else console.log("Revoked");
    break;
  default:
    console.error("Use pair | devices | revoke <id> | reopen-handset");
    process.exitCode = 2;
}
