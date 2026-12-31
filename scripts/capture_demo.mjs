#!/usr/bin/env node
/**
 * RawBeat Automated Demo Media Capture (Playwright + ffmpeg)
 * Launches `python3 dashboard/server.py --demo --port 8766` and captures:
 *  - 6 high-DPI screenshots (1440x900 @2x) -> assets/screenshots/
 *  - Choreographed demo video -> assets/rawbeat-demo.mp4 (H.264)
 *  - Hero looping GIF -> assets/rawbeat-hero.gif
 */

import { spawn, execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const ROOT = process.cwd();
const ASSETS_DIR = path.join(ROOT, "assets");
const SHOTS_DIR = path.join(ASSETS_DIR, "screenshots");
const VIDEO_TMP_DIR = path.join(ASSETS_DIR, "tmp_video");
const PORT = 8766;
const URL = `http://127.0.0.1:${PORT}`;

fs.mkdirSync(SHOTS_DIR, { recursive: true });
fs.mkdirSync(VIDEO_TMP_DIR, { recursive: true });

function loadPlaywright() {
  try {
    return require("playwright");
  } catch {
    return null;
  }
}

async function waitForServer(timeoutMs = 15000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    try {
      const res = await fetch(`${URL}/api/today`);
      if (res.ok) return;
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error(`Demo server failed to start at ${URL}`);
}

async function main() {
  const pw = loadPlaywright();
  if (!pw) {
    console.error("Playwright not installed. Install with: npm install -D playwright && npx playwright install chromium");
    process.exit(1);
  }

  const server = spawn("python3", ["dashboard/server.py", "--demo", "--port", String(PORT)], {
    cwd: ROOT,
    stdio: ["ignore", "pipe", "pipe"],
  });

  const consoleErrors = [];
  let browser;
  try {
    await waitForServer();

    browser = await pw.chromium.launch({
      headless: true,
      args: ["--use-gl=angle", "--use-angle=swiftshader-webgl", "--enable-unsafe-swiftshader"],
    });

    // 1. High-DPI Screenshots (1440x900 @2x)
    const shotCtx = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      deviceScaleFactor: 2,
    });
    const page = await shotCtx.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error") consoleErrors.push(msg.text());
    });

    await page.goto(URL, { waitUntil: "networkidle" });
    await page.waitForTimeout(1400);
    await page.screenshot({ path: path.join(SHOTS_DIR, "01-home.png") });

    await page.click('.nav-item[data-view="breathe"]');
    await page.waitForTimeout(600);
    await page.click("#breatheStartBtn");
    await page.waitForTimeout(1600);
    await page.screenshot({ path: path.join(SHOTS_DIR, "02-breathe.png") });
    await page.click("#breatheStopBtn");
    await page.waitForTimeout(400);

    await page.click('.nav-item[data-view="strain"]');
    await page.waitForTimeout(900);
    await page.screenshot({ path: path.join(SHOTS_DIR, "03-strain-live.png") });

    await page.click('.nav-item[data-view="sleep"]');
    await page.waitForTimeout(800);
    await page.screenshot({ path: path.join(SHOTS_DIR, "04-sleep-studio.png") });

    await page.click('.nav-item[data-view="journal"]');
    await page.waitForTimeout(800);
    await page.screenshot({ path: path.join(SHOTS_DIR, "05-journal-insights.png") });

    await page.click('.nav-item[data-view="device"]');
    await page.waitForTimeout(900);
    await page.screenshot({ path: path.join(SHOTS_DIR, "06-diagnostics.png") });
    await shotCtx.close();

    // 2. Choreographed 35-40s Video (1280x720)
    const vidCtx = await browser.newContext({
      viewport: { width: 1280, height: 720 },
      recordVideo: { dir: VIDEO_TMP_DIR, size: { width: 1280, height: 720 } },
    });
    const vp = await vidCtx.newPage();
    vp.on("console", (msg) => {
      if (msg.type() === "error") consoleErrors.push(msg.text());
    });
    await vp.goto(URL, { waitUntil: "networkidle" });
    await vp.waitForTimeout(1500);

    // Smooth pointer sweep across Home Daily Trio 3D tilt cards
    for (let x = 280; x <= 1120; x += 28) {
      await vp.mouse.move(x, 260 + Math.sin(x * 0.01) * 40);
      await vp.waitForTimeout(70);
    }
    await vp.waitForTimeout(1200);

    // Breathe: 1 full 4/6 inhale/exhale cycle
    await vp.click('.nav-item[data-view="breathe"]');
    await vp.waitForTimeout(600);
    await vp.click("#breatheStartBtn");
    await vp.waitForTimeout(10500);
    await vp.click("#breatheStopBtn");
    await vp.waitForTimeout(800);

    // Strain & Live
    await vp.click('.nav-item[data-view="strain"]');
    await vp.waitForTimeout(4500);

    // Sleep Studio
    await vp.click('.nav-item[data-view="sleep"]');
    await vp.waitForTimeout(3500);

    // Journal & Insights
    await vp.click('.nav-item[data-view="journal"]');
    await vp.waitForTimeout(3500);

    // Diagnostics
    await vp.click('.nav-item[data-view="device"]');
    await vp.waitForTimeout(3500);

    const videoObj = vp.video();
    await vidCtx.close();
    const rawWebm = await videoObj.path();

    const outMp4 = path.join(ASSETS_DIR, "rawbeat-demo.mp4");
    const outGif = path.join(ASSETS_DIR, "rawbeat-hero.gif");
    const palettePath = path.join(VIDEO_TMP_DIR, "palette.png");

    execFileSync("ffmpeg", [
      "-y", "-i", rawWebm,
      "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "20", "-movflags", "+faststart",
      outMp4,
    ], { stdio: "inherit" });

    execFileSync("ffmpeg", [
      "-y", "-ss", "0", "-t", "12", "-i", outMp4,
      "-vf", "fps=10,scale=720:-1:flags=lanczos,palettegen=max_colors=96:stats_mode=diff",
      palettePath,
    ], { stdio: "inherit" });

    execFileSync("ffmpeg", [
      "-y", "-ss", "0", "-t", "12", "-i", outMp4, "-i", palettePath,
      "-lavfi", "fps=10,scale=720:-1:flags=lanczos[x];[x][1:v]paletteuse=dither=none",
      outGif,
    ], { stdio: "inherit" });

    fs.rmSync(VIDEO_TMP_DIR, { recursive: true, force: true });
    console.log(`Capture complete. Console errors: ${consoleErrors.length}`);
    if (consoleErrors.length > 0) console.error(consoleErrors);
  } finally {
    if (browser) await browser.close();
    server.kill("SIGTERM");
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
