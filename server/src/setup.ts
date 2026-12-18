import { brand } from "./brand.js";
import { pairingLink } from "./devices.js";

function html(value: string) {
  return value.replaceAll("&", "&amp;").replaceAll('"', "&quot;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
}

/** Standalone, no script or third-party assets. The pairing secret is never part of a URL sent to the server. */
export function setupPage(server: string, apk: boolean, claim: boolean, linked: boolean, code?: string, form = "") {
  const deepLink = code && pairingLink(server, code);
  const intent = deepLink?.replace(/^t3talk:/, "intent:") + "#Intent;scheme=t3talk;package=dev.t3talk;end";
  const pair = code ? '<a class="action" href="' + html(intent) + '">In Purple Prompt öffnen</a>' +
    '<details><summary>Link kopieren</summary><p>Kopiere den Link. Tippe in Purple Prompt auf „Kopplungslink einfügen“. Er ist zehn Minuten gültig und kann einmal verwendet werden.</p><code>' +
    html(server + "/#pair=" + code) + '</code></details>' :
    linked ? '<p class="done">Dieses Gerät ist eingerichtet. Starte Purple Prompt über das App-Symbol.</p>' :
    claim ? '<form method="post" action="./setup"><input type="hidden" name="form" value="' + html(form) +
      '"><button class="action">Kopplungslink erstellen</button></form>' :
    '<p>Öffne den einmaligen Kopplungslink deines Servers auf dem Handy.</p>';
  return '<!doctype html><html lang="de"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">' +
    '<title>Purple Prompt · Android</title><style>' +
    '*{box-sizing:border-box}body{margin:0;color:#f7f4ff;background:#100e18 radial-gradient(ellipse at 80% 0,#302141,transparent 58%) no-repeat;font:16px/1.5 system-ui,sans-serif;min-height:100vh}' +
    'main{width:min(92%,460px);margin:auto;padding:40px 10px 56px}header{font-weight:700;font-size:21px;display:flex;align-items:center;gap:12px}svg{color:#d7acff}' +
    'h1{font-size:clamp(34px,8vw,42px);line-height:1.13;letter-spacing:-1.6px;margin:36px 0 17px}p,details{color:#c4bbd6;margin:8px 0 18px}' +
    'section{padding:24px 0;border-top:1px solid #ffffff20}h2{font-size:18px;margin:0}b{color:#d9b8ff;margin-right:8px;font-size:15px}' +
    '.action{font:inherit;color:#2d153d;background:#c5a8ff;padding:14px 18px;border:0;border-radius:32px;text-decoration:none;display:block;width:100%;text-align:center;font-weight:650;cursor:pointer}' +
    '.done{color:#9edfc6}details{font-size:14px;margin:16px 0}code{overflow-wrap:anywhere;user-select:all;display:block;padding:12px;border-radius:12px;background:#272032}</style>' +
    '<main>' + brand + '<p>Speziell für T3 Code entwickelt. Diese inoffizielle App ist unabhängig von T3 Tools, Inc.</p>' +
    (code ? '<h1>Verbinde dein Handy.</h1><p>Bestätige die Verbindung in der App. Der Link funktioniert nur einmal.</p>' + pair :
    linked && apk ? '<h1>Dein Handy ist<br>verbunden.</h1><p class="done">Die Kopplung bleibt beim Update erhalten.</p>' +
      '<section><h2>Purple Prompt aktualisieren</h2><p>Lade die APK herunter, öffne sie und wähle „Aktualisieren“. Lass die bisherige App installiert.</p>' +
      '<a class="action" href="./purpleprompt.apk">Update für Android laden</a></section>' +
      '<section><h2>Nach dem Update</h2><p>Öffne Purple Prompt einmal. Unter Einstellungen kannst du die Kompaktansicht freigeben, die Stimme ändern oder den Audio-Boost aktivieren.</p></section>' :
    '<h1>Dein T3 Code.<br>Jetzt mit Stimme.</h1><p>Sprich mit deinen Projekten, während deine Agenten weiterarbeiten.</p>' +
    (apk ? '<section><h2><b>01</b> App installieren</h2><p>Lade die APK auf Android herunter und öffne sie. Erlaube die Installation bei Bedarf für diesen Browser.</p><a class="action" href="./purpleprompt.apk">Purple Prompt für Android laden</a></section>' : '') +
    '<section><h2><b>' + (apk ? '02' : '01') + '</b> Handy koppeln</h2>' +
      (apk ? '<p>Kehre nach der Installation hierher zurück. Lass dein privates Netzwerk verbunden.</p>' : '') + pair + '</section>' +
    '<section><h2><b>' + (apk ? '03' : '02') + '</b> Lossprechen</h2><p>Tippe aufs Mikrofon und erlaube den Zugriff. Unter Einstellungen kannst du Purple Prompt als digitalen Assistenten auswählen.</p></section>') +
    '</main></html>';
}
