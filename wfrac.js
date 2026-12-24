// Local protocol of the Mitsubishi Heavy Industries WF-RAC Wi-Fi module.
// Ported from pywfrac (MIT, see NOTICE), which documents the reverse-engineering work.
//
// The module listens on <scheme>://<ip>:51443/beaver/command/<command> (POST only).
// Older firmware (WF-RAC) speaks plain HTTP, newer branches (WF-RAC-HTTPS, WCBN4612L)
// HTTPS with a self-signed certificate and a 2016 mbedTLS stack.
//
// State travels as a base64 "airconStat": a COMMAND block and a RECEIVE block, each
// 18 bytes + variable segments + CRC16. A write is always a full state frame: fields
// without their set-bit are ignored, so we send the current state back with only the
// desired change applied.

import http from 'node:http';
import https from 'node:https';
import { constants as cryptoConstants } from 'node:crypto';
import { indoorTemp, outdoorTemp } from './temp-tables.js';

export const PORT = 51443;

export const Mode = Object.freeze({ AUTO: 0, COOL: 1, HEAT: 2, FAN: 3, DRY: 4 });
export const MODE_NAMES = ['auto', 'cool', 'heat', 'fan', 'dry'];

const CMD_MODE = [0x20, 0x28, 0x30, 0x2c, 0x24];
const RCV_MODE = [0x00, 0x08, 0x10, 0x0c, 0x04];
const CMD_AIRFLOW = [0x0f, 0x08, 0x09, 0x0a, 0x0e];
const RCV_AIRFLOW = [0x07, 0x00, 0x01, 0x02, 0x06];
const CMD_WIND_UD = [[192, 128], [128, 128], [128, 144], [128, 160], [128, 176]];
const CMD_WIND_LR = [[3, 16], [2, 16], [2, 17], [2, 18], [2, 19], [2, 20], [2, 21], [2, 22]];
const NO_SEGMENTS = [1, 255, 255, 255, 255];

const emptyBlock = () => [0, 0, 0, 0, 0, 0xff, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];

/** CRC16-CCITT (poly 0x1021, init 0xFFFF), as appended little-endian to each block. */
export function crc16(bytes) {
  let crc = 0xffff;
  for (const b of bytes) {
    crc ^= b << 8;
    for (let i = 0; i < 8; i++) crc = crc & 0x8000 ? ((crc << 1) ^ 0x1021) & 0xffff : (crc << 1) & 0xffff;
  }
  return crc;
}

const withCrc = (bytes) => {
  const crc = crc16(bytes);
  return [...bytes, crc & 0xff, crc >> 8];
};

/** Decodes an airconStat string into a state object. */
export function decode(base64) {
  const d = [...Buffer.from(base64, 'base64')];
  const start = d[18] * 4 + 21;
  const c = d.slice(start, start + 18);
  const segments = d.slice(start + 19, d.length - 2);

  const modelNrRaw = c[0] & 0x7f;
  const modelNr = modelNrRaw === 3 ? 2 : [0, 1, 2].indexOf(modelNrRaw);
  const s = {
    power: (c[2] & 0x03) === 1,
    mode: RCV_MODE.indexOf(c[2] & 0x3c),
    presetTemp: c[4] / 2,
    airFlow: RCV_AIRFLOW.indexOf(c[3] & 0x0f),
    windUD: (c[2] & 0xc0) === 0x40 ? 0 : [0, 16, 32, 48].indexOf(c[3] & 0xf0) + 1,
    windLR: (c[12] & 0x03) === 1 ? 0 : [0, 1, 2, 3, 4, 5, 6].indexOf(c[11] & 0x1f) + 1,
    entrust: (c[12] & 0x0c) === 4,
    // The module pins byte 12 to 1 on units with the legacy bus signature, which then never
    // report their left/right vane or 3D auto. Anything else proves that they do; a 1 alone
    // proves nothing, as it is also an extended unit with its left/right vane on swing.
    vaneLRReported: c[12] !== 1,
    coolHotJudge: (c[8] & 0x08) === 0,
    modelNrRaw,
    modelNr,
    vacant: (c[10] & 1) !== 0,
    selfClean: modelNr === 1 || modelNr === 2 ? (c[15] & 1) !== 0 : false,
    compressorRunning: (c[9] & 0x02) !== 0,
    errorCode: c[6] & 0x80 ? `M${String(c[6] & 0x7f).padStart(2, '0')}` : (c[6] & 0x7f) === 0 ? null : `E${c[6] & 0x7f}`,
    indoorTemp: null,
    outdoorTemp: null,
  };
  for (let i = 0; i + 3 < segments.length; i += 4) {
    if (segments[i] !== 0x80) continue;
    if (segments[i + 1] === 0x10) s.outdoorTemp = outdoorTemp[segments[i + 2]];
    if (segments[i + 1] === 0x20) s.indoorTemp = indoorTemp[segments[i + 2]];
  }
  return s;
}

/**
 * Whether a unit's model line has a left/right vane and 3D auto, per the official app's
 * capability table: every model group except the ceiling cassettes (64).
 */
export const modelHasVaneLR = (modelNrRaw) => modelNrRaw !== 64;

function commandBlock(s) {
  const b = emptyBlock();
  b[2] |= s.power ? 3 : 2;
  b[2] |= CMD_MODE[s.mode];
  b[3] |= CMD_AIRFLOW[s.airFlow];
  const [ud2, ud3] = CMD_WIND_UD[s.windUD] ?? [0, 0];
  b[2] |= ud2;
  b[3] |= ud3;
  const [lr12, lr11] = CMD_WIND_LR[s.windLR] ?? [0, 0];
  b[12] |= lr12;
  b[11] |= lr11;
  b[4] |= Math.trunc(s.presetTemp / 0.5) + 128;
  b[12] |= s.entrust ? 12 : 8;
  if (!s.coolHotJudge) b[8] |= 8;
  if (s.modelNr === 1) b[10] |= s.vacant ? 1 : 0;
  if (s.modelNr === 1 || s.modelNr === 2) b[12] |= s.selfClean ? 144 : 128;
  return b;
}

function receiveBlock(s) {
  const b = emptyBlock();
  if (s.power) b[2] |= 1;
  b[2] |= RCV_MODE[s.mode];
  b[3] |= RCV_AIRFLOW[s.airFlow];
  if (s.windUD === 0) b[2] |= 64;
  else if (s.windUD >= 2 && s.windUD <= 4) b[3] |= (s.windUD - 1) * 16;
  if (s.windLR === 0) b[12] |= 1;
  else if (s.windLR >= 1 && s.windLR <= 7) b[11] |= s.windLR - 1;
  b[4] |= Math.trunc(s.presetTemp / 0.5);
  if (s.entrust) b[12] |= 4;
  if (!s.coolHotJudge) b[8] |= 8;
  b[0] |= s.modelNrRaw;
  if (s.modelNr === 1) b[10] |= s.vacant ? 1 : 0;
  if (s.modelNr === 1 || s.modelNr === 2) b[12] |= s.selfClean ? 144 : 128;
  return b;
}

/** Encodes a complete desired state into an airconStat string. */
export function encode(s) {
  if (!(s.mode in CMD_MODE)) throw new Error(`unknown mode ${s.mode}`);
  if (!(s.airFlow in CMD_AIRFLOW)) throw new Error(`unknown fan speed ${s.airFlow}`);
  const bytes = [...withCrc([...commandBlock(s), ...NO_SEGMENTS]), ...withCrc([...receiveBlock(s), ...NO_SEGMENTS])];
  return Buffer.from(bytes).toString('base64');
}

/**
 * The unit answered, but not with success. `code` is stable for clients to translate:
 *   unit_refused     - non-zero result, cause unknown
 *   unit_busy        - another client wrote within the last minute and holds the unit's
 *                      60-second write lock; `retryAfterS` says when it lapses
 *   no_account_slot  - the unit would not register us: its four account slots are taken
 *   bad_response     - the reply was not the expected JSON
 */
export class WfRacError extends Error {
  constructor(code, message, result, retryAfterS) {
    super(message);
    this.code = code;
    this.result = result;
    if (retryAfterS != null) this.retryAfterS = retryAfterS;
  }
}

/** A unit holds at most this many accounts; a full table refuses new ones (it never evicts). */
export const ACCOUNT_SLOTS = 4;

/** An applied write locks out every other client for this long. */
export const WRITE_LOCK_S = 60;

/**
 * The account every AirLAN client registers with a unit, the Android app included, so that
 * AirLAN takes one of the unit's four slots however many phones use it. The module has no
 * authentication: an operatorId only marks an account slot, it guards nothing. Writers are
 * told apart by deviceId, which stays per installation (the write lock keys on it).
 */
export const AIRLAN_OPERATOR_ID = '98c7ec9c-1dac-4e5f-8d16-a145f58a38db';

/**
 * How a unit wants its write commands. Reading is the same on all firmware.
 *
 * V2 ("account management V2", module firmware from November 2026) sends setAirconStat,
 * updateAccountInfo and deleteAccountInfo with apiVer "2.0" and the unit's own MAC, which is
 * its airconId, as the account. Every client of the unit, Smart M-Air included, shares that
 * one account, so it is never deleted and there are no slots to run out of. Firmware from
 * then on refuses the V1 form. See par. 2.5 of the WF-RAC module reference in
 * blues-sechseck/Mitsubishi-WF-RAC-Integration.
 */
export const AccountFormat = Object.freeze({ V1: 'V1', V2: 'V2' });
const API_VERSION = { V1: '1.0', V2: '2.0' };
/** How long a unit reports its write lock after a write. */
const LOCK_S = { V1: WRITE_LOCK_S, V2: 1 };
/** What firmware with account management V2 answers to a command in the V1 format. */
const RESULT_WRONG_FORMAT = 20;
/** The model group the official app treats as ZT, which it judges by the wireless version. */
const ZT = 3;

/** The rule the official app applies to the versions getAirconStat reports ("010", "142"). */
export function accountFormat({ modelNrRaw, wireless, mcu }) {
  const n = (version) => Number.parseInt(version ?? '', 10);
  const v2 = modelNrRaw === ZT ? n(wireless) >= 40 : (n(mcu) >= 140 && n(mcu) <= 199) || (n(mcu) >= 220 && n(mcu) <= 299);
  return v2 ? AccountFormat.V2 : AccountFormat.V1;
}

const nowS = () => Math.round(Date.now() / 1000);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// The HTTPS firmware runs mbedTLS 2.4 (2016): self-signed certificate, legacy ciphers
// and legacy renegotiation. Verification is pointless against a self-signed per-unit
// certificate, so it is off; the trade-off is the same as pywfrac's permissive context.
const legacyTls = {
  rejectUnauthorized: false,
  checkServerIdentity: () => undefined,
  minVersion: 'TLSv1',
  ciphers: 'DEFAULT:@SECLEVEL=0',
  secureOptions: cryptoConstants.SSL_OP_LEGACY_SERVER_CONNECT,
};

const CONNECT_TIMEOUT_MS = 6000;
/** Generous: a unit with a weak Wi-Fi signal can take several seconds to answer. */
const READ_TIMEOUT_MS = 10_000;

const tagged = (message, code, cause) => Object.assign(new Error(message, { cause }), { code });

/**
 * What a failed request says about the unit (see WfRacClient's scheme handling):
 *   'unreachable'    - nothing accepted the connection: off the network, between Wi-Fi
 *                      associations, or not listening on its port for the moment
 *   'no_answer'      - connected, but no answer in time: busy, slow or stuck
 *   'wrong_protocol' - it answered in the other protocol (plain HTTP to TLS or the reverse)
 *   'other'          - anything else, e.g. a connection cut halfway
 */
export function failureKind(e) {
  if (e instanceof WfRacError) return 'other';
  const code = e.code ?? '';
  if (['EUNREACHABLE', 'ECONNREFUSED', 'EHOSTUNREACH', 'ENETUNREACH', 'EHOSTDOWN', 'EADDRNOTAVAIL'].includes(code)) return 'unreachable';
  if (code === 'ENOANSWER') return 'no_answer';
  const text = `${code} ${e.message ?? ''}`.toLowerCase();
  if (code.startsWith('HPE_') || ['wrong version number', 'wrong_version_number', 'packet length too long', 'packet_length_too_long', 'unknown protocol'].some((t) => text.includes(t))) return 'wrong_protocol';
  return 'other';
}

/**
 * One POST without keep-alive. Deliberately node:http and not fetch: the module's
 * embedded web server only reads a body that arrives in the same TCP packet as the
 * headers, and fetch (undici) sends them separately - the module then answers
 * "501 Not supported this command". Timeouts are told apart (see failureKind): getting no
 * connection is not the same as getting no answer on one.
 */
function post(scheme, host, port, command, payload, { connectTimeoutMs = CONNECT_TIMEOUT_MS, readTimeoutMs = READ_TIMEOUT_MS } = {}) {
  const body = JSON.stringify(payload);
  const transport = scheme === 'https' ? https : http;
  return new Promise((resolve, reject) => {
    const req = transport.request(
      {
        host,
        port,
        path: `/beaver/command/${command}`,
        method: 'POST',
        agent: false,
        headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body) },
        ...(scheme === 'https' ? legacyTls : {}),
      },
      (res) => {
        let text = '';
        res.setEncoding('utf8');
        res.on('data', (c) => (text += c));
        res.on('end', () => {
          try {
            resolve(JSON.parse(text));
          } catch {
            reject(new WfRacError('bad_response', `unexpected reply (HTTP ${res.statusCode}): ${text.slice(0, 80)}`));
          }
        });
      },
    );
    req.on('socket', (socket) => {
      const noConnection = setTimeout(
        () => req.destroy(tagged(`no connection within ${connectTimeoutMs} ms`, 'EUNREACHABLE')),
        connectTimeoutMs,
      );
      socket.once('connect', () => {
        clearTimeout(noConnection);
        socket.setTimeout(readTimeoutMs, () => req.destroy(tagged(`connected, no answer within ${readTimeoutMs / 1000} s`, 'ENOANSWER')));
      });
      socket.once('close', () => clearTimeout(noConnection));
    });
    req.on('error', reject);
    req.end(body);
  });
}

/** The last requests to one unit, kept in memory for a diagnostics report. Nothing personal goes in. */
export class RequestTrace {
  #entries = [];
  /** What getAirconStat tells about the module: firmType, wireless and MCU version, account count. */
  module = null;
  /** The AccountFormat write commands go out in; null until the unit has been read. */
  format = null;

  constructor(capacity = 30) {
    this.capacity = capacity;
  }

  /** `result` is the unit's result code; null with `error` when no answer came back. */
  add(entry) {
    if (this.#entries.length === this.capacity) this.#entries.shift();
    this.#entries.push(entry);
  }

  entries() {
    return [...this.#entries];
  }

  #notes = [];

  /** Something that happened to the unit besides a request: it moved, the network was searched. */
  note(text, at = Date.now()) {
    if (this.#notes.length === this.capacity) this.#notes.shift();
    this.#notes.push({ at, text });
  }

  notes() {
    return [...this.#notes];
  }
}

/** What went wrong with a request, in a few words for the diagnostics report. */
function describe(e) {
  switch (failureKind(e)) {
    case 'unreachable': return `unreachable (${e.code === 'EUNREACHABLE' ? e.message : e.code})`;
    case 'no_answer': return e.message;
    case 'wrong_protocol': return `other protocol: ${e.code ?? ''} ${String(e.message).slice(0, 60)}`.trim();
    default: return `${e.code ?? e.name}: ${String(e.message).slice(0, 80)}`;
  }
}

/**
 * Talks to one module. The module handles one connection at a time and wants at least
 * a second between requests, so all requests go through a queue.
 *
 * The scheme (http/https) is discovered on first contact and exposed as `scheme` so the
 * caller can persist it. A known scheme is only given up when the unit answers in the other
 * protocol; a unit that is out of reach, slow or busy keeps it. Trying the other scheme then
 * would send a TLS handshake to a plain-HTTP module (or the reverse), which occupies the
 * module's one connection for nothing and doubles the time each failed request takes.
 *
 * Which AccountFormat the write commands take follows from the firmware each getAirconStat
 * reports, so a unit that is updated while the server runs is noticed at the next read.
 */
export class WfRacClient {
  #queue = Promise.resolve();
  #lastRequestAt = 0;
  #registered = new Map(); // airconId -> the format our account was registered in
  /**
   * airconId -> what the last read told: `firmware`, `remoteList`, and `proven`, the format
   * the unit took a registration in after refusing the one accountFormat() gives.
   */
  #modules = new Map();
  #ownLockUntil = new Map(); // airconId -> the `expires` our own last write set

  /**
   * `trace` records the last requests (and what getAirconStat says about the module) for a
   * diagnostics report; pass the same one to every client of a unit to keep it across them.
   */
  constructor({ host, port = PORT, scheme = null, deviceId, operatorId = AIRLAN_OPERATOR_ID, minIntervalMs = 1100, trace = new RequestTrace(), timeouts = {} }) {
    this.host = host;
    this.timeouts = timeouts;
    this.trace = trace;
    this.port = port;
    this.scheme = scheme;
    this.deviceId = deviceId;
    this.operatorId = operatorId;
    this.minIntervalMs = minIntervalMs;
  }

  async #send(command, payload) {
    const known = this.scheme;
    if (known) {
      try {
        return await post(known, this.host, this.port, command, payload, this.timeouts);
      } catch (e) {
        if (failureKind(e) !== 'wrong_protocol') throw e;
        // The unit speaks the other protocol now (a firmware update): find out which.
        this.scheme = null;
        this.trace.note(`answered in another protocol than ${known}: detecting it again`);
      }
    }
    let lastError;
    const candidates = known === 'http' ? ['https', 'http'] : ['http', 'https'];
    for (const scheme of candidates) {
      try {
        const body = await post(scheme, this.host, this.port, command, payload, this.timeouts);
        this.scheme = scheme;
        return body;
      } catch (e) {
        // Nothing listens, or it is slow or busy: the other protocol would not fare better.
        if (['unreachable', 'no_answer'].includes(failureKind(e))) throw e;
        lastError = e;
      }
    }
    throw lastError;
  }

  request(command, contents, { operatorId = this.operatorId, format = AccountFormat.V1 } = {}) {
    const queued = Date.now();
    const run = async () => {
      const wait = this.#lastRequestAt + this.minIntervalMs - Date.now();
      if (wait > 0) await new Promise((r) => setTimeout(r, wait));
      const started = Date.now();
      let result = null;
      let error = null;
      try {
        const body = await this.#send(command, {
          apiVer: API_VERSION[format],
          command,
          deviceId: this.deviceId,
          operatorId,
          timestamp: Math.round(Date.now() / 1000),
          ...(contents ? { contents } : {}),
          // 0: from the local network, 1: through the cloud.
          ...(format === AccountFormat.V2 && command === 'setAirconStat' ? { opemode: 0 } : {}),
        });
        result = body.result;
        if (body.result !== 0) throw new WfRacError('unit_refused', `unit refused ${command} (result ${body.result})`, body.result);
        return body.contents;
      } catch (e) {
        if (result === null) error = describe(e);
        throw e;
      } finally {
        this.#lastRequestAt = Date.now();
        this.trace.add({ at: started, command, ms: this.#lastRequestAt - started, result, error, waitedMs: started - queued });
      }
    };
    const p = this.#queue.then(run, run);
    this.#queue = p.catch(() => {});
    return p;
  }

  getDeviceInfo() {
    return this.request('getDeviceInfo', {});
  }

  #formatOf(module) {
    return module.proven ?? accountFormat(module.firmware);
  }

  #remember(airconId, module) {
    const before = this.#modules.get(airconId);
    this.#modules.set(airconId, module);
    const format = this.#formatOf(module);
    this.trace.format = format;
    if (before && this.#formatOf(before) !== format) this.trace.note(`commands now go out as ${format}`);
    return format;
  }

  async #module(airconId) {
    if (!this.#modules.has(airconId)) await this.getStat(airconId);
    return this.#modules.get(airconId);
  }

  /**
   * The unit's state, plus `lockedForS`: how long another client's write lock still runs
   * (0 when nobody else holds it), `accounts`: occupied account slots, and `format`: the
   * AccountFormat its write commands take. Reads neither take nor test the write lock.
   */
  async getStat(airconId) {
    const contents = await this.request('getAirconStat', { airconId });
    this.trace.module = {
      firmType: contents.firmType ?? null,
      wireless: contents.wireless?.firmVer ?? null,
      mcu: contents.mcu?.firmVer ?? null,
      accounts: contents.numOfAccount ?? null,
    };
    const state = decode(contents.airconStat);
    const firmware = { modelNrRaw: state.modelNrRaw, wireless: this.trace.module.wireless, mcu: this.trace.module.mcu };
    const before = this.#modules.get(airconId);
    const unchanged = before && JSON.stringify(before.firmware) === JSON.stringify(firmware);
    const format = this.#remember(airconId, { firmware, remoteList: contents.remoteList ?? [], proven: unchanged ? before.proven : undefined });
    return { contents, state, lockedForS: this.#lockedForS(airconId, contents), accounts: contents.numOfAccount ?? null, format };
  }

  /**
   * `expires` is when the last writer's lock lapses, on the module's clock - which every
   * request sets from its own timestamp, so it compares with ours directly. A lock our own
   * last write set does not count: the unit lets its holder through.
   */
  #lockedForS(airconId, contents) {
    const expires = Number(contents.expires);
    if (!Number.isFinite(expires)) return 0;
    if (Math.abs(expires - (this.#ownLockUntil.get(airconId) ?? -Infinity)) <= 2) return 0;
    return Math.max(0, expires - nowS());
  }

  async setStat(airconId, state) {
    const format = this.#formatOf(await this.#module(airconId));
    const contents = await this.request(
      'setAirconStat',
      { airconId, airconStat: encode(state) },
      { operatorId: format === AccountFormat.V2 ? airconId : this.operatorId, format },
    );
    this.#ownLockUntil.set(airconId, nowS() + LOCK_S[format]);
    return decode(contents.airconStat);
  }

  /**
   * Writes require a registered account (4 slots per unit). Re-registering the same id is
   * idempotent. A full table refuses a new account; that is told apart from other refusals
   * by the unit's account count. Under V2 there is one shared account and no such thing.
   *
   * Registers in the format the firmware calls for. Result 20 means the unit wants the other
   * one (a unit the rule misses): that is tried once, and kept when it works. Other refusals
   * say nothing about the format. Returns the format registered in.
   */
  async registerAccount(airconId, timezone) {
    let format = this.#formatOf(await this.#module(airconId));
    try {
      await this.#register(airconId, timezone, format);
    } catch (e) {
      if (e.result !== RESULT_WRONG_FORMAT) throw e;
      format = format === AccountFormat.V1 ? AccountFormat.V2 : AccountFormat.V1;
      await this.#register(airconId, timezone, format);
      this.#remember(airconId, { ...this.#modules.get(airconId), proven: format });
    }
    this.#registered.set(airconId, format);
    return format;
  }

  async #register(airconId, timezone, format) {
    if (format === AccountFormat.V2) {
      // Registering again overwrites the entry every client shares. It is listed only when
      // its owner switched remote access on, which ours (remote 0) would switch off.
      const listed = this.#modules.get(airconId).remoteList.some((id) => String(id).toLowerCase() === airconId.toLowerCase());
      if (listed) return;
      await this.request('updateAccountInfo', { accountId: airconId, airconId, remote: 0, timezone }, { operatorId: airconId, format });
      return;
    }
    try {
      await this.request('updateAccountInfo', { accountId: this.operatorId, airconId, remote: 0, timezone });
    } catch (e) {
      if (e.code !== 'unit_refused' || e.result === RESULT_WRONG_FORMAT) throw e;
      const { accounts } = await this.getStat(airconId).catch(() => ({ accounts: null }));
      if (accounts == null || accounts >= ACCOUNT_SLOTS) {
        throw new WfRacError('no_account_slot', `unit ${airconId} has no free account slot (${accounts ?? '?'} of ${ACCOUNT_SLOTS} taken)`, e.result);
      }
      throw e;
    }
  }

  /**
   * Frees the slot of account `accountId` on the unit, sending the request as that account.
   * A unit answers result 1 for an account it does not hold: the slot is free already. A V2
   * unit is never asked to delete anything: its one account is every app's.
   */
  async deleteAccount(airconId, accountId) {
    if (this.#formatOf(await this.#module(airconId)) === AccountFormat.V2) return;
    if (accountId === this.operatorId) this.#registered.delete(airconId);
    try {
      await this.request('deleteAccountInfo', { accountId, airconId }, { operatorId: accountId });
    } catch (e) {
      if (!(e.code === 'unit_refused' && (e.result === 1 || e.result === RESULT_WRONG_FORMAT))) throw e;
    }
  }

  /**
   * Moves this installation from its own account (`legacyOperatorId`, from AirLAN 0.1.1 and
   * older, one per installation) to the shared one: frees the old slot first, which makes
   * room on a full unit, then registers the shared account.
   */
  async migrateAccount(airconId, legacyOperatorId, timezone) {
    if (legacyOperatorId && legacyOperatorId !== this.operatorId) await this.deleteAccount(airconId, legacyOperatorId);
    await this.registerAccount(airconId, timezone);
  }

  /**
   * Applies `change` to the unit's current state and writes it; returns the state written,
   * with the temperatures the unit reported back. On a refusal it finds out why:
   *  - another client holds the write lock: waits for it to lapse when that takes at most
   *    `waitUpToS` (calling `onWait(seconds)`) and tries once more, or throws unit_busy;
   *  - otherwise our account may be gone (deleted, or never registered): registers again,
   *    which throws no_account_slot when the unit is full, and tries once more.
   */
  async change(airconId, change, { timezone, waitUpToS = 20, onWait } = {}) {
    if (!this.#registered.has(airconId)) await this.registerAccount(airconId, timezone);
    const attempt = async () => {
      const { state, format } = await this.getStat(airconId);
      // An update while we were running changes the format, and with it the account.
      if (this.#registered.get(airconId) !== format) await this.registerAccount(airconId, timezone);
      const next = { ...state, ...change };
      const echoed = await this.setStat(airconId, next);
      return { ...next, indoorTemp: echoed.indoorTemp ?? state.indoorTemp, outdoorTemp: echoed.outdoorTemp ?? state.outdoorTemp };
    };
    try {
      return await attempt();
    } catch (e) {
      if (e.code !== 'unit_refused') throw e;
      const { lockedForS } = await this.getStat(airconId);
      if (lockedForS > 0) {
        if (lockedForS > waitUpToS) throw this.#busy(airconId, lockedForS, e.result);
        onWait?.(lockedForS);
        await sleep((lockedForS + 1) * 1000);
      } else {
        await this.registerAccount(airconId, timezone);
      }
      try {
        return await attempt();
      } catch (again) {
        if (again.code !== 'unit_refused') throw again;
        const { lockedForS: left } = await this.getStat(airconId).catch(() => ({ lockedForS: 0 }));
        throw left > 0 ? this.#busy(airconId, left, again.result) : again;
      }
    }
  }

  #busy(airconId, seconds, result) {
    return new WfRacError('unit_busy', `unit ${airconId} is in use by another client for ${seconds} s`, result, seconds);
  }
}
