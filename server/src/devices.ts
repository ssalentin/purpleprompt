import { createHash, randomBytes, randomUUID } from "node:crypto";
import { readFileSync, writeFileSync, mkdirSync, renameSync, readdirSync, unlinkSync } from "node:fs";
import { join } from "node:path";
import { PublicError } from "./errors.js";

export type Device = { id: string; created: number; name: string };
type Ticket = { expires: number; source: "admin" | "handset" };

function key(raw: string) {
  return createHash("sha256").update(raw).digest("hex");
}

export function atomic(path: string, value: unknown) {
  const temp = path + "." + randomUUID();
  writeFileSync(temp, JSON.stringify(value) + "\n", { mode: 0o600, flag: "wx" });
  renameSync(temp, path);
}

export function read<T>(path: string): T | undefined {
  try {
    return JSON.parse(readFileSync(path, "utf8")) as T;
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code === "ENOENT") return;
    throw e;
  }
}

export type MainThread = { projectId: string; threadId: string };

/** A device stores references, never the T3 transcript, files, prompt or project path. */
export class MainThreads {
  constructor(private readonly dir: string) {}
  private file(device: string) { return join(this.dir, "mains-" + key(device) + ".json"); }
  list(device: string): MainThread[] {
    const saved = read<MainThread[]>(this.file(device));
    if (saved === undefined) return [];
    if (!Array.isArray(saved) || !saved.every(row => row && typeof row.projectId === "string" &&
        typeof row.threadId === "string" && row.projectId && row.threadId)) {
      throw new PublicError(500, "main_store", "Gespeicherte Hauptthreads konnten nicht geladen werden.");
    }
    return saved;
  }
  get(device: string, project: string) {
    return this.list(device).find(m => m.projectId === project)?.threadId;
  }
  set(device: string, projectId: string, threadId?: string) {
    const current = this.list(device).filter(row => row.projectId !== projectId);
    if (threadId) current.push({ projectId, threadId });
    if (!current.length) { this.clear(device); return; }
    mkdirSync(this.dir, { mode: 0o700, recursive: true });
    atomic(this.file(device), current);
  }
  clear(device: string) {
    try { unlinkSync(this.file(device)); }
    catch (e) { if ((e as NodeJS.ErrnoException).code !== "ENOENT") throw e; }
  }
}

/** Plaintext capabilities are returned only once. Files on disk are addressed by their digest. */
export class Devices {
  constructor(private readonly dir: string, private readonly now = Date.now) {
    mkdirSync(dir, { mode: 0o700, recursive: true });
  }
  private file(type: string, identifier: string) {
    return join(this.dir, type + "-" + key(identifier) + ".json");
  }
  private entries(prefix: string) {
    return readdirSync(this.dir).filter(x => x.startsWith(prefix) && x.endsWith(".json"))
      .map(x => join(this.dir, x));
  }
  list(): Device[] {
    return this.entries("device-").map(path => read<Device>(path)).filter(d => !!d);
  }
  get claimed() {
    return !!read<{id: string}>(join(this.dir, "handset.json")) || this.list().length > 0;
  }
  reopenHandset() {
    if (this.list().length) throw Error("A device is still paired");
    const path = join(this.dir, "handset.json");
    if (read(path)) unlinkSync(path);
  }
  revoke(id: string) {
    for (const path of this.entries("device-")) {
      if (read<Device>(path)?.id === id) {
        unlinkSync(path);
        new MainThreads(this.dir).clear(id);
        return true;
      }
    }
    return false;
  }
  issue(source: Ticket["source"] = "admin") {
    const now = this.now();
    // Handset enrolment is opt-in at the reverse proxy and only for the first device.
    if (source === "handset" && this.claimed) {
      throw new PublicError(409, "linked", "Bereits eingerichtet. Für weitere Geräte einen Kopplungscode auf dem Server erstellen.");
    }
    for (const path of this.entries("pair-")) {
      const t = read<Ticket>(path);
      if (t && (t.expires <= now || (t.source === "handset" && source === "handset"))) unlinkSync(path);
    }
    const code = randomBytes(18).toString("base64url");
    atomic(this.file("pair", code), { expires: now + 10 * 60 * 1000, source });
    return code;
  }
  exchange(code: string, name: string, trustedHandset: boolean) {
    const path = this.file("pair", code);
    const ticket = read<Ticket>(path);
    if (!ticket || ticket.expires <= this.now() ||
        (ticket.source === "handset" && (!trustedHandset || this.claimed))) {
      throw new PublicError(401, "invalid_code", "Der Kopplungscode ist ungültig oder abgelaufen.");
    }
    // No yield between checking and consuming a one-use ticket.
    unlinkSync(path);
    const token = randomBytes(32).toString("base64url");
    const device = { id: randomUUID(), name: name.replace(/[\x00-\x1f\x7f]/g, "").slice(0, 60), created: this.now() };
    atomic(this.file("device", token), device);
    // Revoking a lost device must not implicitly reopen its bootstrap URL.
    if (ticket.source === "handset") atomic(join(this.dir, "handset.json"), { id: device.id });
    return { token, device };
  }
  authenticate(header?: string) {
    const token = /^Bearer ([\w-]{43})$/.exec(header || "")?.[1];
    const device = token && read<Device>(this.file("device", token));
    if (!device) throw new PublicError(401, "unpaired", "Bitte dieses Telefon mit dem Server verbinden.");
    return device;
  }
}

export function pairingLink(server: string, code: string) {
  return "t3talk://pair?server=" + encodeURIComponent(server) + "&code=" + encodeURIComponent(code);
}
