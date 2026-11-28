const { test, expect, mockApi, makeStatus } = require('./fixtures');

test.use({ viewport: { width: 320, height: 720 }, isMobile: true, hasTouch: true });

async function mockAndroid(page, { tab, lang } = {}) {
  const api = await mockApi(page);
  await page.addInitScript(({ tab, lang }) => {
    if (tab) localStorage.setItem('sld.tab', tab);
    if (lang) localStorage.setItem('sld.lang', lang);
    window.androidCalls = [];
    window.StarlinkNative = {
      async postMessage(message) {
        const { id, kind, cmd, params, method, body } = JSON.parse(message);
        window.androidCalls.push(kind);
        if (kind !== 'api') return;
        if (cmd === 'gps_off' && window.holdGps) {
          await new Promise(resolve => { window.completeGps = resolve; });
        }
        const query = new URLSearchParams({ ...params, cmd });
        const response = await fetch(`api.php?${query}`, { method, body: body ? JSON.stringify(body) : null });
        const result = await response.json();
        this.onmessage({ data: JSON.stringify({ id, result }) });
      },
    };
  }, { tab, lang });
  return api;
}

test('keeps Android on the English connection screen until the dish responds', async ({ page }) => {
  const api = await mockAndroid(page, { tab: 'router', lang: 'es' });
  api.override('status', { ok: false, error: 'Device connection timed out' });
  await page.goto('/');
  await expect(page.getByRole('heading', { name: 'Connect to Starlink to continue…' })).toBeVisible();
  await expect(page.locator('#dashboard')).toBeHidden();
  await expect.poll(() => api.requests).toEqual(['status']);
  await page.getByRole('button', { name: 'Exit' }).click();
  await expect.poll(() => page.evaluate(() => window.androidCalls.includes('exit'))).toBe(true);
  await expect(page.getByText('Device connection timed out')).toHaveCount(0);

  api.override('status', undefined);
  await expect(page.locator('#dashboard')).toBeVisible({ timeout: 10000 });
  await expect(page.locator('#androidConnection')).toBeHidden();
  await expect(page.locator('#tab-router')).toBeVisible();
  await expect(page.locator('#routerClients')).toContainText('MacBook');

  api.override('status', { ok: false, error: 'Device connection timed out' });
  await page.locator('#btnRefresh').click();
  await expect(page.locator('#androidConnection')).toBeVisible();
  await expect(page.locator('#dashboard')).toBeHidden();
});

test('fits the Android dashboard and tabs on a narrow phone with long device data', async ({ page }) => {
  const api = await mockAndroid(page);
  const longValue = 'firmware-release-'.repeat(30);
  api.override('status', () => {
    const status = makeStatus(api.dev);
    status.dishGetStatus.deviceInfo.softwareVersion = longValue;
    return { ok: true, data: status };
  });
  api.override('router_clients', { ok: true, data: { wifiGetClients: { clients: [
    { name: longValue, ipAddress: '192.168.1.20', macAddress: 'aa:bb:cc:dd:ee:ff', signalStrength: -51 },
  ] } } });
  await page.goto('/');
  await expect(page.locator('#device')).toContainText(longValue);
  await expect(page.locator('#tabs button')).toHaveCount(8);
  for (const tab of ['overview', 'history', 'obstruction', 'router', 'speedtest', 'debug', 'raw']) {
    await page.locator(`[data-tab="${tab}"]`).click();
    if (tab === 'router') await expect(page.locator('#routerClients')).toContainText(longValue);
    const fit = await page.evaluate(() => ({
      page: document.querySelector('#dashboard').scrollWidth <= innerWidth,
      tabs: [...document.querySelectorAll('#tabs button')].every(button => button.getBoundingClientRect().right <= innerWidth),
    }));
    expect(fit, tab).toEqual({ page: true, tabs: true });
  }

  await page.setViewportSize({ width: 720, height: 360 });
  await page.locator('[data-tab="router"]').click();
  expect(await page.locator('#dashboard').evaluate(dashboard => dashboard.scrollWidth <= innerWidth)).toBe(true);
});

test('confirms Android GPS inline and keeps the dashboard visible during a brief connection interruption', async ({ page }) => {
  const api = await mockAndroid(page);
  await page.goto('/');
  const gps = page.locator('#gpsSwitch');
  const confirmation = page.locator('#gpsConfirm');
  await expect(gps).toBeEnabled();
  await gps.click();
  await expect(confirmation).toBeVisible();
  await expect(page.locator('#confirmDlg')).toBeHidden();
  await page.locator('#gpsCancel').click();
  expect(api.posts).toEqual([]);

  await page.evaluate(() => { window.holdGps = true; });
  await gps.click();
  await page.locator('#gpsAccept').click();
  await expect(gps).toHaveAttribute('aria-busy', 'true');
  await expect(page.locator('#dashboard')).toBeVisible();
  await expect(confirmation).toBeHidden();
  let transient = true;
  api.override('status', () => {
    if (!transient) return { ok: true, data: makeStatus(api.dev) };
    transient = false;
    return { ok: false, error: 'Device connection timed out' };
  });
  await page.evaluate(() => window.completeGps());
  await expect(gps).toHaveAttribute('aria-checked', 'false');
  await expect.poll(() => transient).toBe(false);
  await expect(page.locator('#androidConnection')).toBeHidden();
  await expect(page.locator('#banner')).toBeHidden();
  await expect(page.locator('#connState')).toHaveText('Connected');

  await gps.click();
  await page.locator('#gpsAccept').click();
  await expect(gps).toHaveAttribute('aria-checked', 'true');
  expect(api.posts.map(post => post.cmd)).toEqual(['gps_off', 'gps_on']);
});
