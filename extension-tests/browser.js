/** Finds a browser already on this computer. Nothing is downloaded by running the tests. */
import { existsSync, readdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

const caches = [process.env.PLAYWRIGHT_BROWSERS_PATH, join(homedir(), 'Library/Caches/ms-playwright'),
  join(homedir(), '.cache/ms-playwright'), join(homedir(), 'AppData/Local/ms-playwright')].filter(Boolean);
const inside = [
  'chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing',
  'chrome-mac-x64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing',
  'chrome-mac/Chromium.app/Contents/MacOS/Chromium', 'chrome-linux64/chrome', 'chrome-linux/chrome', 'chrome-win64/chrome.exe', 'chrome-win/chrome.exe'];

/** Playwright's Chromium. The end-to-end test needs this one: Chrome itself no longer loads extensions from a flag. */
export const chromiumPath = process.env.CHROMIUM ?? caches.filter(existsSync)
  .flatMap(cache => readdirSync(cache).filter(d => /^chromium-\d+$/.test(d)).sort().reverse().flatMap(d => inside.map(p => join(cache, d, p))))
  .find(existsSync);

const installed = ['/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', '/usr/bin/google-chrome', '/usr/bin/chromium',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'].find(existsSync);

export const anyBrowser = chromiumPath ?? installed;
export const howTo = 'no browser found: run "npx playwright-core install chromium"';
