// CI-only: renders tools/sample.musicxml with the app's sheet page in headless Chromium,
// steps the playback cursor, and prints screenshots as base64 into the log.
import { chromium } from "playwright";
import fs from "fs";
import path from "path";

const xml = fs.readFileSync("tools/sample.musicxml", "utf8");
const page_url = "file://" + path.resolve("app/src/main/assets/sheet/index.html");

const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 412, height: 915 }, deviceScaleFactor: 1 });
page.on("console", (m) => console.log("CONSOLE", m.type(), m.text()));
page.on("pageerror", (e) => console.log("PAGEERROR", e.message));
await page.addInitScript((xml) => {
  window.__ready = false;
  window.TEST = {
    getXml: () => xml, getBpm: () => "96", getOffset: () => "0", getZoom: () => "0.75",
    onReady: () => { window.__ready = true; }, log: (m) => console.log(m),
  };
}, xml);
await page.goto(page_url);
await page.waitForFunction(() => window.__ready === true, null, { timeout: 30000 }).catch(() => console.log("NOT READY"));
console.log("STAMPS", await page.evaluate(() => JSON.stringify(stamps.slice(0, 40))));
const shot = async (name) => {
  const b = await page.screenshot({ type: "jpeg", quality: 55 });
  console.log(`SHOT ${name} ` + b.toString("base64"));
};
await shot("initial");
await page.evaluate(() => seek(6.3));
await page.waitForTimeout(300);
console.log("CURSOR", await page.evaluate(() => cursorIndex));
await shot("seek");
await browser.close();
