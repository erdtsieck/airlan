// public/app.js in a stand-in for the browser: just enough of the DOM for it to render, so
// that its handlers can be called and its requests seen.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const LIVING = 'fa4e00000001';
const BEDROOM = 'fa4e00000002';

const settle = async () => {
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
};

async function loadApp(t) {
  const elements = new Map();
  const element = () => ({
    innerHTML: '', textContent: '', className: '', hidden: false, style: { setProperty() {} }, listeners: {},
    addEventListener(type, fn) { this.listeners[type] = fn; },
    querySelectorAll: () => [],
  });
  const byId = (id) => elements.get(id) ?? elements.set(id, element()).get(id);
  const patches = [];
  const refused = new Set();
  const units = [LIVING, BEDROOM].map((airconId) => ({
    airconId, name: airconId, host: 'x', online: true, power: true, mode: 'cool', presetTemp: 21, fanSpeed: 'auto', vane: 1, vaneLR: null, timers: {},
  }));
  const globals = {
    document: { getElementById: byId, querySelector: () => null, querySelectorAll: () => [], addEventListener() {}, documentElement: element() },
    localStorage: { getItem: () => null, setItem() {} },
    navigator: { languages: ['en'] },
    addEventListener() {},
    setInterval() {},
    fetch: async (path, options) => {
      const json = (body) => ({ ok: true, json: async () => structuredClone(body) });
      if (path.startsWith('locales/')) return json(JSON.parse(readFileSync(new URL(`../public/${path}`, import.meta.url))));
      if (options.method === 'GET') return json(units);
      const id = path.split('/').pop();
      const body = JSON.parse(options.body);
      if (refused.has(id)) return { ok: false, json: async () => ({ error: { code: 'unit_refused' } }) };
      patches.push([id, body.presetTemp]);
      return json(Object.assign(units.find((u) => u.airconId === id), body));
    },
  };
  for (const [name, value] of Object.entries(globals)) {
    const before = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, { value, configurable: true, writable: true });
    t.after(() => (before ? Object.defineProperty(globalThis, name, before) : delete globalThis[name]));
  }
  t.mock.timers.enable({ apis: ['setTimeout'] });
  // A fresh copy of the module for each test.
  await import(`../public/app.js?${encodeURIComponent(t.name)}`);
  await settle();

  return {
    patches,
    refused,
    status: () => byId('statusText').textContent,
    dismiss: () => byId('statusClose').onclick(),
    async show(id) {
      byId('units').listeners.click({ target: { closest: () => ({ dataset: { id } }) } });
    },
    warmer: () => byId('up').onclick(),
    shown: () => /<div class="setpoint"><b>([^<]*)</.exec(byId('view').innerHTML)[1],
    async pass(ms) {
      t.mock.timers.tick(ms);
      await settle();
    },
  };
}

test('a temperature goes to the unit it was tapped for, also after switching units', async (t) => {
  const app = await loadApp(t);
  app.warmer();
  app.show(BEDROOM);
  assert.equal(app.shown(), '21.0°', 'the other unit does not show it');
  await app.pass(700);
  assert.deepEqual(app.patches, [[LIVING, 21.5]]);
});

test('tapping on another unit does not drop the first one\'s temperature', async (t) => {
  const app = await loadApp(t);
  app.warmer();
  app.show(BEDROOM);
  await app.pass(300);
  app.warmer();
  app.warmer();
  await app.pass(700);
  assert.deepEqual(app.patches, [[LIVING, 21.5], [BEDROOM, 22]]);
});

test('back on a unit, further taps count on from what it was about to get', async (t) => {
  const app = await loadApp(t);
  app.warmer();
  app.show(BEDROOM);
  app.show(LIVING);
  assert.equal(app.shown(), '21.5°');
  app.warmer();
  await app.pass(700);
  assert.deepEqual(app.patches, [[LIVING, 22]]);
  assert.equal(app.shown(), '22.0°');
});

test('a failure says which unit it is about when another one is shown, until it is dismissed', async (t) => {
  const app = await loadApp(t);
  app.refused.add(LIVING);
  app.warmer();
  await app.pass(700);
  assert.match(app.status(), /^The unit refused the command/);
  app.show(BEDROOM);
  assert.match(app.status(), new RegExp(`^${LIVING}: The unit refused the command`));
  app.dismiss();
  assert.equal(app.status(), '');
});
