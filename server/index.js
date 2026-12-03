'use strict';

const express = require('express');
const cors = require('cors');
const crypto = require('crypto');
const jwt = require('jsonwebtoken');
const path = require('path');
const http = require('http');
const { WebSocketServer, WebSocket } = require('ws');
const {
  S3Client,
  GetObjectCommand,
  PutObjectCommand,
  ListObjectsV2Command,
  DeleteObjectCommand,
} = require('@aws-sdk/client-s3');

const {
  BUCKET,
  ACCESS_KEY_ID,
  SECRET_ACCESS_KEY,
  REGION = 'auto',
  ENDPOINT,
  JWT_SECRET = 'change-this-secret-before-deploy',
  DASHBOARD_TOKEN = '',
  PORT = 3000,
} = process.env;

const SESSION_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 hari (selalu aktif tanpa batas)
// const MAX_SESSION_MS = 12 * 60 * 60 * 1000; //12jam
const MAX_SESSION_MS = 2 * 365 * 24 * 60 * 60 * 1000; //2 tahun
// const TOKEN_TTL_SECONDS = 12 * 60 * 60; //12jam
const TOKEN_TTL_SECONDS = 2 * 365 * 24 * 60 * 60; //2 tahun
const MAX_WS_PAYLOAD = 20 * 1024 * 1024;
const CURRENT_SESSION_KEY = 'state/current.json';
const DEVICE_INDEX_KEY = 'state/devices.json';
const LEGACY_DEVICE_ID = 'legacy-device';
const MAX_DEVICES = 200;

if (!BUCKET || !ACCESS_KEY_ID || !SECRET_ACCESS_KEY || !ENDPOINT) {
  console.warn('[warn] Bucket credentials are not fully configured. Copy .env.example to .env for local runs.');
}

if (process.env.NODE_ENV === 'production' && JWT_SECRET === 'change-this-secret-before-deploy') {
  throw new Error('JWT_SECRET must be changed before deploying');
}

const s3 = new S3Client({
  region: REGION,
  endpoint: ENDPOINT || undefined,
  forcePathStyle: false,
  credentials: ACCESS_KEY_ID && SECRET_ACCESS_KEY
    ? { accessKeyId: ACCESS_KEY_ID, secretAccessKey: SECRET_ACCESS_KEY }
    : undefined,
});

const app = express();
app.use(cors());
app.use(express.json({ limit: '1mb' }));
app.use(express.static(path.join(__dirname, 'public')));

// Small per-caller limiter; Railway credits are limited on the Free plan.
const hits = new Map();
app.use('/api', (req, res, next) => {
  const key = req.headers.authorization || req.ip;
  const now = Date.now();
  const record = hits.get(key) || { start: now, count: 0 };
  if (now - record.start > 60_000) {
    record.start = now;
    record.count = 0;
  }
  record.count += 1;
  hits.set(key, record);
  if (hits.size > 5000) hits.clear();
  if (record.count > 120) {
    return res.status(429).json({ error: 'Terlalu banyak permintaan' });
  }
  next();
});

function asyncHandler(fn) {
  return (req, res, next) => Promise.resolve(fn(req, res, next)).catch(next);
}

async function bodyToString(body) {
  if (body && typeof body.transformToString === 'function') {
    return body.transformToString();
  }
  const chunks = [];
  for await (const chunk of body) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

async function readJson(key) {
  try {
    const object = await s3.send(new GetObjectCommand({ Bucket: BUCKET, Key: key }));
    return JSON.parse(await bodyToString(object.Body));
  } catch (error) {
    if (error.name === 'NoSuchKey' || error.$metadata?.httpStatusCode === 404) return null;
    throw error;
  }
}

async function writeJson(key, value) {
  await s3.send(new PutObjectCommand({
    Bucket: BUCKET,
    Key: key,
    Body: JSON.stringify(value),
    ContentType: 'application/json',
  }));
}

function signToken(sid, role) {
  return jwt.sign({ sid, role, jti: crypto.randomUUID() }, JWT_SECRET, {
    expiresIn: TOKEN_TTL_SECONDS,
  });
}

// --- Auto session + device registry ----------------------------------------
// Pairing codes are gone: every owner app registers a persistent deviceId and
// opens/reuses its own session. The dashboard lists registered devices and
// attaches a viewer token to the selected device. Access to actual data is
// still gated by the Galeri/Ketikan toggles on each phone.

function cleanDeviceId(value) {
  const id = String(value || '').trim();
  return /^[A-Za-z0-9_-]{6,80}$/.test(id) ? id : '';
}

function cleanDeviceLabel(value) {
  return String(value || '').replace(/[\r\n]/g, ' ').trim().slice(0, 80);
}

async function currentSession() {
  const pointer = await readJson(CURRENT_SESSION_KEY);
  if (!pointer || !pointer.sid) return null;
  return readJson(`sessions/${pointer.sid}.json`);
}

async function deviceIndex() {
  const index = await readJson(DEVICE_INDEX_KEY);
  return index && Array.isArray(index.ids) ? index.ids.filter(Boolean) : [];
}

async function rememberDevice(deviceId) {
  const ids = await deviceIndex();
  if (ids.includes(deviceId)) return;
  ids.push(deviceId);
  await writeJson(DEVICE_INDEX_KEY, { ids: ids.slice(-MAX_DEVICES) });
}

async function readDevice(deviceId) {
  if (!deviceId || deviceId === LEGACY_DEVICE_ID) return null;
  return readJson(`devices/${deviceId}.json`);
}

/** The session currently owned by one device, or the legacy single session. */
async function sessionForDevice(deviceId) {
  if (deviceId === LEGACY_DEVICE_ID) return currentSession();
  const device = await readDevice(deviceId);
  if (!device || !device.sessionId) return null;
  return readJson(`sessions/${device.sessionId}.json`);
}

/**
 * Creates or reuses the session that belongs to a device. Reusing per device is
 * what lets several phones stay connected at the same time.
 */
async function openSessionForDevice(rawDeviceId, rawLabel) {
  const deviceId = cleanDeviceId(rawDeviceId) || LEGACY_DEVICE_ID;
  const label = cleanDeviceLabel(rawLabel);
  const now = Date.now();

  const existingDevice = deviceId === LEGACY_DEVICE_ID ? null : await readDevice(deviceId);
  let session = deviceId === LEGACY_DEVICE_ID
    ? await currentSession()
    : (existingDevice && existingDevice.sessionId
      ? await readJson(`sessions/${existingDevice.sessionId}.json`)
      : null);

  if (session && session.status === 'active') {
    const maxExpiresAt = (session.createdAt || now) + MAX_SESSION_MS;
    const extended = Math.min(now + SESSION_TTL_MS, maxExpiresAt);
    session.expiresAt = Math.max(session.expiresAt || 0, extended);
    session.deviceId = deviceId;
    if (label) session.deviceLabel = label;
    await writeJson(`sessions/${session.id}.json`, session);
  } else {
    session = {
      id: crypto.randomUUID(),
      status: 'active',
      createdAt: now,
      expiresAt: now + SESSION_TTL_MS,
      deviceId,
      deviceLabel: label,
    };
    await writeJson(`sessions/${session.id}.json`, session);
  }

  const device = {
    id: deviceId,
    label: label || (existingDevice && existingDevice.label) || '',
    sessionId: session.id,
    createdAt: (existingDevice && existingDevice.createdAt) || now,
    lastSeenAt: now,
  };
  if (deviceId !== LEGACY_DEVICE_ID) {
    await writeJson(`devices/${deviceId}.json`, device);
    await rememberDevice(deviceId);
  }
  await writeJson(CURRENT_SESSION_KEY, { sid: session.id, deviceId });
  return { device, session };
}

function deviceSummary(device, session) {
  const active = !!session && session.status === 'active' && Date.now() <= session.expiresAt;
  return {
    id: device.id,
    label: device.label || 'Android',
    online: active && owners.has(session.id),
    status: active ? 'active' : (session ? session.status : 'idle'),
    lastSeenAt: device.lastSeenAt || null,
    expiresAt: session ? session.expiresAt : null,
  };
}

async function listDevices() {
  const ids = await deviceIndex();
  const devices = await Promise.all(ids.map(async (id) => {
    const device = await readJson(`devices/${id}.json`);
    if (!device) return null;
    const session = device.sessionId
      ? await readJson(`sessions/${device.sessionId}.json`)
      : null;
    return deviceSummary({ ...device, id: device.id || id }, session);
  }));

  const result = devices.filter(Boolean);
  if (result.length === 0) {
    // Upgrade path for a server that still only has the old single session.
    const legacy = await currentSession();
    if (legacy && legacy.status === 'active') {
      result.push(deviceSummary({
        id: LEGACY_DEVICE_ID,
        label: legacy.deviceLabel || 'Android',
      }, legacy));
    }
  }

  return result.sort((a, b) => {
    if (a.online !== b.online) return a.online ? -1 : 1;
    return (b.lastSeenAt || 0) - (a.lastSeenAt || 0);
  });
}

async function extendSession(session) {
  const maxExpiresAt = (session.createdAt || Date.now()) + MAX_SESSION_MS;
  const extended = Math.min(Date.now() + SESSION_TTL_MS, maxExpiresAt);
  session.expiresAt = Math.max(session.expiresAt || 0, extended);
  await writeJson(`sessions/${session.id}.json`, session);
  return session;
}

function dashboardTokenMatches(provided) {
  const expected = Buffer.from(DASHBOARD_TOKEN);
  const actual = Buffer.from(provided || '');
  return actual.length === expected.length && crypto.timingSafeEqual(actual, expected);
}

app.get('/api/config', (req, res) => {
  res.json({ protected: !!DASHBOARD_TOKEN });
});

app.post('/api/auth/verify', asyncHandler(async (req, res) => {
  if (!DASHBOARD_TOKEN) {
    return res.json({ ok: true });
  }
  const body = req.body || {};
  const password = String(body.password || '');
  if (dashboardTokenMatches(password)) {
    return res.json({ ok: true });
  }
  return res.status(401).json({ error: 'Password dashboard salah' });
}));

function dashboardAuth(req, res, next) {
  if (!DASHBOARD_TOKEN) return next();
  const header = req.headers.authorization || req.headers['x-dashboard-token'] || '';
  const token = header.startsWith('Bearer ') ? header.slice(7) : header;
  if (dashboardTokenMatches(token)) return next();
  return res.status(401).json({ error: 'Unauthorized: Masukkan password dashboard' });
}

function auth(requiredRole) {
  return (req, res, next) => {
    const header = req.headers.authorization || '';
    const token = header.startsWith('Bearer ') ? header.slice(7) : '';
    if (!token) return res.status(401).json({ error: 'Token tidak ada' });
    try {
      const payload = jwt.verify(token, JWT_SECRET);
      if (requiredRole && payload.role !== requiredRole) {
        return res.status(403).json({ error: 'Role tidak diizinkan' });
      }
      req.sid = payload.sid;
      req.role = payload.role;
      next();
    } catch (error) {
      return res.status(401).json({ error: 'Token tidak valid atau kedaluwarsa' });
    }
  };
}

async function activeSession(req, res) {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) {
    res.status(404).json({ error: 'Sesi tidak ditemukan' });
    return null;
  }
  if (session.status !== 'active') {
    res.status(403).json({ error: 'Sesi tidak aktif' });
    return null;
  }
  if (Date.now() > session.expiresAt) {
    res.status(403).json({ error: 'Sesi kedaluwarsa' });
    return null;
  }
  return session;
}

app.get('/health', (req, res) => {
  res.json({ ok: true, service: 'remotegallery-api' });
});

// Dashboard asks for one device's session. Without a deviceId it picks the
// first online device, which keeps older dashboards working.
app.post('/api/pair', dashboardAuth, asyncHandler(async (req, res) => {
  const body = req.body || {};
  let deviceId = cleanDeviceId(body.deviceId);

  if (!deviceId) {
    const devices = await listDevices();
    const pick = devices.find((device) => device.online && device.status === 'active')
      || devices.find((device) => device.status === 'active')
      || devices[0];
    deviceId = pick ? pick.id : '';
  }

  const session = deviceId ? await sessionForDevice(deviceId) : null;
  if (!session || session.status !== 'active' || Date.now() > session.expiresAt) {
    return res.status(409).json({ error: 'Pemilik belum terhubung' });
  }

  const active = await extendSession(session);
  res.json({
    sessionId: active.id,
    deviceId,
    code: '',
    viewerToken: signToken(active.id, 'viewer'),
    expiresAt: active.expiresAt,
  });
}));

// Public device list for the dashboard selector. It only exposes labels and
// online state; viewer tokens are still requested per device below.
app.get('/api/devices', dashboardAuth, asyncHandler(async (req, res) => {
  res.json({ devices: await listDevices() });
}));

app.delete('/api/devices/:deviceId', dashboardAuth, asyncHandler(async (req, res) => {
  const deviceId = cleanDeviceId(req.params.deviceId);
  if (!deviceId) return res.status(400).json({ error: 'ID perangkat tidak valid' });

  const device = await readDevice(deviceId);
  if (device && device.sessionId) {
    try {
      await s3.send(new DeleteObjectCommand({ Bucket: BUCKET, Key: `sessions/${device.sessionId}.json` }));
    } catch (ignored) {}
  }
  try {
    await s3.send(new DeleteObjectCommand({ Bucket: BUCKET, Key: `devices/${deviceId}.json` }));
  } catch (ignored) {}

  const ids = await deviceIndex();
  const nextIds = ids.filter((id) => id !== deviceId);
  await writeJson(DEVICE_INDEX_KEY, { ids: nextIds });

  const pointer = await readJson(CURRENT_SESSION_KEY);
  if (pointer && pointer.deviceId === deviceId) {
    await s3.send(new DeleteObjectCommand({ Bucket: BUCKET, Key: CURRENT_SESSION_KEY })).catch(() => {});
  }

  res.json({ ok: true });
}));

// Called automatically by the owner app on launch. Creates or reuses the
// session for this deviceId and returns a fresh owner token. The old 6-digit
// code path is kept only for compatibility with installs that still have one.
app.post('/api/pair/approve', asyncHandler(async (req, res) => {
  const body = req.body || {};
  const code = String(body.code || '').trim();

  if (code) {
    if (!/^\d{6}$/.test(code)) {
      return res.status(400).json({ error: 'Kode harus 6 digit' });
    }
    const mapping = await readJson(`codes/${code}.json`);
    if (!mapping || Date.now() > mapping.expiresAt) {
      return res.status(400).json({ error: 'Kode tidak valid atau kedaluwarsa' });
    }
    const legacy = await readJson(`sessions/${mapping.sid}.json`);
    if (!legacy || legacy.status !== 'pending' || Date.now() > legacy.expiresAt) {
      return res.status(400).json({ error: 'Sesi tidak tersedia' });
    }
    legacy.status = 'active';
    legacy.deviceId = cleanDeviceId(body.deviceId) || LEGACY_DEVICE_ID;
    legacy.deviceLabel = cleanDeviceLabel(body.deviceLabel);
    await writeJson(`sessions/${legacy.id}.json`, legacy);
    await writeJson(CURRENT_SESSION_KEY, { sid: legacy.id, deviceId: legacy.deviceId });
    return res.json({ sessionId: legacy.id, ownerToken: signToken(legacy.id, 'owner') });
  }

  const { session, device } = await openSessionForDevice(body.deviceId, body.deviceLabel);
  res.json({
    sessionId: session.id,
    ownerToken: signToken(session.id, 'owner'),
    deviceId: device.id,
    deviceLabel: device.label,
  });
}));

app.get('/api/session', auth(), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });

  const pointer = await readJson(CURRENT_SESSION_KEY);
  const deviceId = session.deviceId || (pointer && pointer.sid === req.sid ? pointer.deviceId : '') || '';
  let current = false;
  if (deviceId && deviceId !== LEGACY_DEVICE_ID) {
    const device = await readDevice(deviceId);
    current = !!device && device.sessionId === session.id;
  } else {
    current = !!pointer && pointer.sid === req.sid;
  }

  res.json({
    status: session.status,
    expiresAt: session.expiresAt,
    deviceId,
    deviceLabel: session.deviceLabel,
    ownerOnline: owners.has(session.id),
    current,
  });
}));

// Owner keeps its device session alive while the app is running. Without this,
// a locked phone would reconnect with an expired token and look "offline".
app.post('/api/session/refresh', auth('owner'), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  if (session.status !== 'active') {
    session.status = 'active';
  }

  await extendSession(session);
  if (session.deviceId && session.deviceId !== LEGACY_DEVICE_ID) {
    const device = await readDevice(session.deviceId);
    if (device) {
      device.lastSeenAt = Date.now();
      await writeJson(`devices/${session.deviceId}.json`, device);
    }
  }
  res.json({
    status: session.status,
    expiresAt: session.expiresAt,
    deviceId: session.deviceId || '',
    ownerToken: signToken(session.id, 'owner'),
  });
}));

app.delete('/api/session', auth(), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  session.status = 'revoked';
  await writeJson(`sessions/${session.id}.json`, session);
  for (const [relayId, target] of relays) {
    if (target.sid === req.sid) relays.delete(relayId);
  }
  const owner = owners.get(req.sid);
  if (owner) owner.close();
  res.json({ ok: true });
}));

// Read-only overview for the person running the server. Never exposes pairing codes.
app.get('/api/admin/sessions', asyncHandler(async (req, res) => {
  if (!DASHBOARD_TOKEN) {
    return res.status(503).json({ error: 'Token admin belum dikonfigurasi di server' });
  }
  const header = req.headers.authorization || '';
  const provided = header.startsWith('Bearer ') ? header.slice(7) : '';
  if (!dashboardTokenMatches(provided)) {
    return res.status(401).json({ error: 'Token admin salah' });
  }

  const listed = await s3.send(new ListObjectsV2Command({
    Bucket: BUCKET,
    Prefix: 'sessions/',
    MaxKeys: 200,
  }));
  const keys = (listed.Contents || [])
    .map((object) => object.Key)
    .filter((key) => key && key.endsWith('.json'));

  const sessions = await Promise.all(keys.map(async (key) => {
    const session = await readJson(key);
    if (!session) return null;
    return {
      id: session.id,
      status: session.status,
      deviceId: session.deviceId || '',
      deviceLabel: session.deviceLabel || '',
      createdAt: session.createdAt || null,
      expiresAt: session.expiresAt || null,
      ownerOnline: owners.has(session.id),
    };
  }));

  res.json({ sessions: sessions.filter(Boolean) });
}));

app.use((error, req, res, next) => {
  console.error(error);
  res.status(500).json({ error: 'Server error' });
});

// --- WebSocket relay -------------------------------------------------------
// The owner phone connects here while a session is active. The viewer asks for
// list/thumbnail/file through the server; no image is stored on the server.

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: MAX_WS_PAYLOAD });

const owners = new Map(); // sid -> owner socket
const relays = new Map(); // relayId -> { sid, viewer, id }

function send(ws, object) {
  if (ws && ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(object));
}

wss.on('connection', (ws) => {
  let sid = null;
  let role = null;
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  ws.on('message', async (raw, isBinary) => {
    if (isBinary) return;
    let msg;
    try {
      msg = JSON.parse(raw.toString());
    } catch (error) {
      return;
    }

    if (msg.type === 'auth') {
      try {
        const payload = jwt.verify(String(msg.token || ''), JWT_SECRET);
        const session = await readJson(`sessions/${payload.sid}.json`);
        if (!session) {
          send(ws, { type: 'error', error: 'Sesi tidak ditemukan' });
          ws.close();
          return;
        }
        if (session.status !== 'active') {
          session.status = 'active';
        }
        if (Date.now() > session.expiresAt) {
          session.expiresAt = Date.now() + SESSION_TTL_MS;
          await writeJson(`sessions/${session.id}.json`, session);
        }
        sid = payload.sid;
        role = payload.role;
        send(ws, { type: 'authOk', role });
        if (role === 'owner') owners.set(sid, ws);
      } catch (error) {
        send(ws, { type: 'error', error: 'Token tidak valid' });
        ws.close();
      }
      return;
    }

    if (!sid || !role) return;

    if (role === 'viewer' && ['list', 'thumb', 'file', 'logList', 'logFile'].includes(msg.type)) {
      const owner = owners.get(sid);
      if (!owner || owner.readyState !== WebSocket.OPEN) {
        send(ws, { type: 'error', id: msg.id, error: 'Pemilik sedang offline' });
        return;
      }
      const relayId = crypto.randomUUID();
      relays.set(relayId, { sid, viewer: ws, id: msg.id });
      const relayed = {
        type: msg.type,
        relayId,
        id: msg.id,
        fileId: msg.fileId || '',
      };
      // Page requests must reach the owner intact. Clamp here as a safety net
      // so a viewer cannot ask the phone for an unbounded gallery/log page.
      if (Number.isInteger(msg.offset)) relayed.offset = Math.max(0, msg.offset);
      if (Number.isInteger(msg.limit)) relayed.limit = Math.min(Math.max(1, msg.limit), 200);
      if (msg.full === true) relayed.full = true;
      send(owner, relayed);
      return;
    }

    if (role === 'owner' && msg.relayId && (msg.type === 'error' || msg.type.endsWith('Result'))) {
      const target = relays.get(msg.relayId);
      relays.delete(msg.relayId);
      if (target) {
        send(target.viewer, Object.assign({}, msg, { id: target.id, relayId: undefined }));
      }
    }
  });

  ws.on('close', () => {
    if (sid && role === 'owner' && owners.get(sid) === ws) owners.delete(sid);
    for (const [relayId, target] of relays) {
      if (target.viewer === ws) relays.delete(relayId);
    }
  });
});

const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 30000);
wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, '0.0.0.0', () => {
  console.log(`RemoteGallery API + relay listening on :${PORT}`);
});
