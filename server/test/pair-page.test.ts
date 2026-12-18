import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { runInNewContext } from "node:vm";
import { installerPage, pairScript, pairScriptHash } from "../src/pair-page.js";

const base = "https://talk.example.net:8443/subdir";
const code = "one_TIME-example_2345";
const url = base + "/#pair=" + code;

function openPage(href: string, allowClipboard = true) {
  const elements = {
    pair: { hidden: true, dataset: { server: base } },
    open: { href: "" },
    copy: { dataset: { copied: "Copied" }, textContent: "Copy", onclick: undefined as undefined | (() => Promise<void>) },
    manual: { hidden: true, textContent: "" },
    missing: { hidden: false },
  };
  const writes: string[] = [];
  runInNewContext(pairScript, {
    URL, location: new URL(href),
    document: { getElementById: (id: keyof typeof elements) => elements[id] },
    navigator: { clipboard: { writeText: async (s: string) => {
      if (!allowClipboard) throw Error("permission denied");
      writes.push(s);
    } } },
  });
  return { ...elements, writes };
}

test("a private URL fragment enables an explicit app launch and a separate copy action", async () => {
  const view = openPage(url);
  assert.equal(view.pair.hidden, false);
  assert.equal(view.missing.hidden, true);
  assert.equal(view.open.href, "intent://pair?server=" + encodeURIComponent(base) +
    "&code=" + code + "#Intent;scheme=t3talk;package=dev.t3talk;end");
  assert.deepEqual(view.writes, []);
  assert.equal(view.manual.hidden, true);
  await view.copy.onclick!();
  assert.deepEqual(view.writes, [url]);
  assert.equal(view.copy.textContent, "Copied");
  const fallback = openPage(url, false);
  await fallback.copy.onclick!();
  assert.equal(fallback.manual.hidden, false);
  assert.equal(fallback.manual.textContent, url);
});

test("wrong host, path, port, query, missing or malformed fragment cannot supply credentials", () => {
  for (const bad of [base + "/", url.replace("talk.", "other."), url.replace(":8443", ""),
    url.replace("subdir", "other"), url.replace("/#", "/?x#"), url + "&pair=aaaa",
    url + "%20", url.replace(code, "tiny"), url.replace(code, "a".repeat(129))]) {
    const view = openPage(bad);
    assert.ok(view.pair.hidden && !view.missing.hidden);
    assert.equal(view.open.href, "");
    assert.equal(view.manual.textContent, "");
    assert.equal(view.copy.onclick, undefined);
  }
});

test("the pairing page is localized, self-contained and covered by the exact CSP script hash", () => {
  for (const german of [true, false]) for (const apk of [true, false]) {
    const html = installerPage(base, apk, german);
    assert.ok(html.includes('lang="' + (german ? "de" : "en") + '"'));
    assert.ok(html.includes(german ? "Speziell für T3 Code entwickelt" : "Built specifically for T3 Code"));
    assert.ok(html.includes("T3 Tools, Inc."));
    assert.ok(html.includes(german ? "Purple Prompt öffnen" : "Open Purple Prompt"));
    assert.equal(html.includes('href="./purpleprompt.apk"'), apk);
    assert.ok(!html.includes(code));
    assert.doesNotMatch(html, /<script[^>]+src=|<iframe|<img|<link /);
    const script = /<script>([\s\S]+?)<\/script>/.exec(html)![1];
    assert.equal("sha256-" + createHash("sha256").update(script).digest("base64"), pairScriptHash);
  }
});
