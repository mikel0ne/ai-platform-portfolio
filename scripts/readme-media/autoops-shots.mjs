import { chromium } from 'playwright-core';
import path from 'node:path';

const out = process.argv[2];
const browser = await chromium.launch({ channel: 'chrome', headless: true });
const page = await browser.newPage({ viewport: { width: 1100, height: 1500 }, deviceScaleFactor: 1.5 });
await page.goto('http://autoops.local');
await page.getByRole('button', { name: /readiness y liveness/ }).waitFor();
await page.screenshot({ path: path.join(out, 'autoops-00-start.png') });
await page.getByRole('button', { name: /readiness y liveness/ }).click();
const failed = page.getByText('No he podido consultar');
await page.getByText(/Confianza (alta|media|baja)/).or(failed).first().waitFor({ timeout: Number(process.argv[3] ?? 120000) });
if (await failed.count()) {
  console.log('the search failed, check the backend logs (quota?)');
  await browser.close();
  process.exit(2);
}
await page.screenshot({ path: path.join(out, 'autoops-01-answer.png'), fullPage: true });
console.log((await page.innerText('body')).slice(0, 600));
await browser.close();
