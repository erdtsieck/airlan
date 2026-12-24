// Account management V2 (module firmware from November 2026), against the fake unit. The
// rule and the shape of the writes are shared with the Android tests (account-format.json).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { WfRacClient, WfRacError, accountFormat } from '../wfrac.js';
import { startFakeUnit, FIRMWARE } from '../tools/fake-unit.mjs';
import { report } from '../diagnostics.js';

const vectors = JSON.parse(readFileSync(new URL('./fixtures/account-format.json', import.meta.url)));
const ID = vectors.writes.airconId;
const OWN = 'op-test';
const WRITES = ['setAirconStat', 'updateAccountInfo', 'deleteAccountInfo'];

async function setup(t, options) {
  const fake = await startFakeUnit(options);
  t.after(() => fake.server.close());
  const client = new WfRacClient({ host: '127.0.0.1', port: fake.port, scheme: 'http', deviceId: 'airlan-test', operatorId: OWN, minIntervalMs: 0 });
  const sent = (command) => fake.unit.requests.filter((r) => r.command === command);
  return { ...fake, client, sent };
}

/** A request's shape as the vectors write it, `own` standing for this client's operator id. */
const shape = (r) => ({
  apiVer: r.apiVer,
  operatorId: r.operatorId === OWN ? 'own' : r.operatorId,
  accountId: r.contents.accountId === OWN ? 'own' : (r.contents.accountId ?? null),
  opemode: r.opemode ?? null,
});

test('picks the format the module reference gives for each firmware', () => {
  for (const { name, format, ...firmware } of vectors.format) assert.equal(accountFormat(firmware), format, name);
});

for (const [format, firmware] of [['V1', '010/131'], ['V2', '010/142'], ['V2', '033/222'], ['V2', '054/999']]) {
  test(`registers and operates a ${firmware} unit in ${format}, reading as before`, async (t) => {
    const { unit, client, sent } = await setup(t, { firmware });
    const next = await client.change(ID, { power: true, presetTemp: 23 }, { timezone: 'UTC' });
    assert.deepEqual([next.power, unit.state.power, unit.state.presetTemp], [true, true, 23]);
    for (const [command, expected] of Object.entries(vectors.writes[format])) {
      assert.equal(sent(command).length, 1, `${command}: once, in the right format at the first try`);
      assert.deepEqual(shape(sent(command)[0]), expected, command);
    }
    assert.deepEqual([...unit.accounts], [format === 'V2' ? ID : OWN]);
    for (const r of sent('getAirconStat')) assert.deepEqual([r.apiVer, r.operatorId], ['1.0', OWN]);
  });
}

test('a unit that is updated while in use is written to in V2 from the next write on', async (t) => {
  const { unit, client, sent } = await setup(t);
  await client.change(ID, { power: true }, { timezone: 'UTC' });
  unit.firmware = FIRMWARE['033/222'];
  unit.lock = { writer: null, expires: 0 };
  await client.change(ID, { presetTemp: 24 }, { timezone: 'UTC' });
  assert.equal(unit.state.presetTemp, 24);
  assert.deepEqual(sent('setAirconStat').map((r) => r.apiVer), ['1.0', '2.0'], 'no V1 write was tried on the new firmware');
  assert.ok(unit.accounts.has(ID));
  assert.match(client.trace.notes().at(-1).text, /V2/);
});

test('result 20 on registering tries the other format once: a unit the rule misses', async (t) => {
  // A WCBN4612L that is not a ZT: its MCU says 999, so the rule says V1.
  const { unit, client, sent } = await setup(t, { firmware: '054/999', model: 1 });
  await client.change(ID, { power: true }, { timezone: 'UTC' });
  assert.equal(unit.state.power, true);
  assert.deepEqual(sent('updateAccountInfo').map((r) => r.apiVer), ['1.0', '2.0']);
  assert.deepEqual(sent('setAirconStat').map((r) => r.apiVer), ['2.0']);
  // Kept while the firmware stays the same: the next read does not put it back on V1.
  assert.equal((await client.getStat(ID)).format, 'V2');
});

test('a refusal that is not result 20 does not switch format', async (t) => {
  const { client, sent } = await setup(t, { accountsTaken: 4 });
  await assert.rejects(client.registerAccount(ID, 'UTC'), (e) => e.code === 'no_account_slot' && e.result === 1);
  assert.deepEqual(sent('updateAccountInfo').map((r) => r.apiVer), ['1.0']);
});

test('under V2 there is no "all places taken"', async (t) => {
  const { client } = await setup(t, { firmware: '010/142', accountsTaken: 4 });
  await assert.rejects(client.registerAccount(ID, 'UTC'), (e) => e instanceof WfRacError && e.code === 'unit_refused');
});

test('a V2 unit is never asked to delete an account, not even the old one of this installation', async (t) => {
  for (const options of [{ firmware: '010/142' }, { firmware: '054/999' }]) {
    const { unit, client, sent } = await setup(t, options);
    unit.accounts.add('legacy-op').add(ID);
    await client.migrateAccount(ID, 'legacy-op', 'UTC');
    await client.deleteAccount(ID, ID);
    assert.deepEqual(sent('deleteAccountInfo'), []);
    assert.deepEqual([...unit.accounts], ['legacy-op', ID]);
  }
});

test('a unit the rule misses takes no V1 delete and is migrated in V2', async (t) => {
  const { unit, client, sent } = await setup(t, { firmware: '054/999', model: 1 });
  unit.accounts.add('legacy-op').add(ID);
  await client.migrateAccount(ID, 'legacy-op', 'UTC');
  assert.ok(sent('deleteAccountInfo').every((r) => r.apiVer === '1.0'), 'only the refused V1 form');
  assert.deepEqual([...unit.accounts], ['legacy-op', ID]);
});

test("the shared V2 account is left alone when it has remote access on", async (t) => {
  const { unit, client, sent } = await setup(t, { firmware: '010/142' });
  unit.accounts.add(ID);
  unit.remote.add(ID); // as Smart M-Air left it
  await client.change(ID, { power: true }, { timezone: 'UTC' });
  assert.deepEqual(sent('updateAccountInfo'), []);
  assert.ok(unit.remote.has(ID));
  assert.equal(unit.state.power, true);
});

test('a V2 write does not leave us seeing our own lock', async (t) => {
  const { client } = await setup(t, { firmware: '010/142' });
  await client.change(ID, { power: true }, { timezone: 'UTC' });
  assert.equal((await client.getStat(ID)).lockedForS, 0);
});

test('the diagnostics report names the command format', async (t) => {
  const { client } = await setup(t, { firmware: '033/222' });
  await client.getStat(ID);
  const text = report({ version: 'x', platform: 'test', unit: { airconId: ID, host: '127.0.0.1' }, state: null, trace: client.trace, now: 0 });
  assert.match(text, /mcu 222/);
  assert.match(text, /Command format: V2/);
});

test('the fake unit with V2 firmware refuses the old format', async (t) => {
  for (const [firmware, setResult] of [['010/142', 20], ['033/222', 2], ['054/999', 20]]) {
    const { unit, client } = await setup(t, { firmware });
    unit.accounts.add(OWN);
    await assert.rejects(client.request('updateAccountInfo', { accountId: OWN, airconId: ID }), (e) => e.result === 20);
    await assert.rejects(client.request('setAirconStat', { airconId: ID, airconStat: '' }), (e) => e.result === setResult);
    assert.ok(WRITES.every((c) => unit.requests.filter((r) => r.command === c && r.apiVer === '2.0').length === 0));
  }
});
