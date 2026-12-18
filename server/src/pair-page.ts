import { brand } from "./brand.js";
import { createHash } from "node:crypto";

// The installer puts the one-time token after '#'. It is never part of a request,
// a server-side template, or a request log. No third-party scripts or resources.
export const pairScript = String.raw`(() => {
  const match = /^pair=([A-Za-z0-9_-]{8,128})$/.exec(location.hash.slice(1));
  if (!match) return;
  const container = document.getElementById("pair");
  const url = container.dataset.server;
  const page = new URL(url + "/");
  if (page.origin !== location.origin || page.pathname !== location.pathname || location.search) return;
  const code = match[1];
  document.getElementById("open").href = "intent://pair?server=" + encodeURIComponent(url) +
    "&code=" + code + "#Intent;scheme=t3talk;package=dev.t3talk;end";
  const manual = document.getElementById("manual");
  const link = page.href + "#" + match[0];
  manual.textContent = link;
  document.getElementById("copy").onclick = async function () {
    try {
      await navigator.clipboard.writeText(link);
      this.textContent = this.dataset.copied;
    } catch { manual.hidden = false; }
  };
  document.getElementById("missing").hidden = true;
  container.hidden = false;
})();`;
export const pairScriptHash = "sha256-" + createHash("sha256").update(pairScript).digest("base64");

export function installerPage(server: string, apk: boolean, german: boolean) {
  const t = (en: string, de: string) => german ? de : en;
  const base = server.replaceAll("&", "&amp;").replaceAll('"', "&quot;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
  return `<!doctype html>
<html lang="${german ? "de" : "en"}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex,nofollow"><title>Purple Prompt · Android</title>
<style>
*{box-sizing:border-box}body{margin:0;color:#f7f4ff;background:#100e18 radial-gradient(ellipse at 87% 1%,#342346,transparent 58%) no-repeat;font:16px/1.5 system-ui,sans-serif;min-height:100vh}
main{width:min(88%,440px);margin:auto;padding:32px 0 42px}header{font-weight:650;font-size:21px;display:flex;align-items:center;gap:12px}
svg,b{color:#d9b8ff}h1{font-size:clamp(32px,8vw,42px);line-height:1.13;letter-spacing:-1.6px;margin:34px 0 10px}p{color:#c8bfd8;margin:8px 0 16px}
section{padding:21px 0;border-top:1px solid #ffffff20}h2{font-size:18px;margin:0}b{margin-right:9px;font-size:15px}
.action,button{font:inherit;border:0;border-radius:32px;display:block;width:100%;text-align:center;cursor:pointer;margin-top:12px;text-decoration:none;padding:14px 16px;font-weight:630}
.action{color:#2d153d;background:#c5a8ff}button,.sub{background:#332843;color:#ebdafc}button{padding:11px 16px;font-size:14px}
code,.host{overflow-wrap:anywhere;user-select:all}code{font:14px/1.4 monospace;color:#e3c9ff}#manual{margin-top:12px}
.host{font-size:14px;color:#dac4f8;margin:0 0 27px}.hint{font-size:14px;margin-bottom:0}small{color:#c8bfd8}
</style></head>
<body><main>${brand}
<h1>${t("Talk to T3 Code<br>with GPT-Live.", "Sprich mit T3 Code<br>über GPT-Live.")}</h1>
<p>${t("Built specifically for T3 Code. This unofficial Android app is independent of T3 Tools, Inc.", "Speziell für T3 Code entwickelt. Diese inoffizielle Android-App ist unabhängig von T3 Tools, Inc.")}</p>
<p class="host">${base}</p>
${apk ? `<section><h2><b>01</b>${t("Install the app", "App installieren")}</h2>
<p>${t("Open the APK on Android and return to this page after installation. Already installed? Go to step 2.", "Öffne die APK auf Android und komm nach der Installation hierher zurück. Schon installiert? Weiter mit Schritt 2.")}</p>
<a class="action sub" href="./purpleprompt.apk">${t("Download Android APK", "Android-APK laden")}</a></section>` : ""}
<section><h2><b>${apk ? "02" : "01"}</b>${t("Pair your phone", "Handy koppeln")}</h2>
<div id="missing"><p>${t("Open the private link from the installer or scan its QR code. To get a new link, run", "Öffne den privaten Link aus dem Installer oder scanne seinen QR-Code. Einen neuen Link erhältst du mit")} <code>./install.sh --pair</code></p></div>
<div id="pair" data-server="${base}" hidden>
<p>${t("Check the server address in the app and confirm. One use, valid for 10 minutes.", "Prüfe die Serveradresse in der App und bestätige. Einmal verwendbar, zehn Minuten gültig.")}</p>
<a id="open" class="action">${t("Open Purple Prompt", "Purple Prompt öffnen")}</a>
<button id="copy" data-copied="${t("Copied · paste in Purple Prompt", "Kopiert · in Purple Prompt einfügen")}">${t("Copy pairing link", "Kopplungslink kopieren")}</button>
<p id="manual" hidden></p>
<p class="hint">${t("If the app doesn’t open, copy the link and choose Set up Purple Prompt → Paste pairing link in Purple Prompt.", "Falls die App nicht öffnet, kopiere den Link. Wähle in Purple Prompt „Purple Prompt einrichten“ und „Kopplungslink einfügen“.")}</p></div>
</section>
<section><h2><b>${apk ? "03" : "02"}</b>${t("Start talking", "Lossprechen")}</h2>
<p>${t("Tap the microphone, grant access and ask “Which T3 projects do I have?”", "Tippe aufs Mikrofon, erlaube den Zugriff und frag „Welche Projekte habe ich in T3?“")}</p></section>
</main><script>${pairScript}</script></body></html>`;
}
