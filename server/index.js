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

const SESSION_TTL_MS = 30 * 60 * 1000;
const MAX_SESSION_MS = 12 * 60 * 60 * 1000;
const TOKEN_TTL_SECONDS = 12 * 60 * 60;
const MAX_WS_PAYLOAD = 20 * 1024 * 1024;
const CURRENT_SESSION_KEY = 'state/current.json';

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

// --- Auto session ----------------------------------------------------------
// Pairing codes are gone: the owner app creates/refreshes a single active
// session on launch, and the dashboard attaches to that same session.
// Access to actual data is still gated by the Galeri/Ketikan toggles on the
// phone; the dashboard only opens the session.

async function currentSession() {
  const pointer = await readJson(CURRENT_SESSION_KEY);
  if (!pointer || !pointer.sid) return null;
  return readJson(`sessions/${pointer.sid}.json`);
}

async function openSession(deviceLabel) {
  const existing = await currentSession();
  if (existing && existing.status === 'active') {
    const maxExpiresAt = (existing.createdAt || Date.now()) + MAX_SESSION_MS;
    const extended = Math.min(Date.now() + SESSION_TTL_MS, maxExpiresAt);
    existing.expiresAt = Math.max(existing.expiresAt || 0, extended);
    if (deviceLabel) existing.deviceLabel = String(deviceLabel).slice(0, 80);
    await writeJson(`sessions/${existing.id}.json`, existing);
    return existing;
  }

  const now = Date.now();
  const session = {
    id: crypto.randomUUID(),
    status: 'active',
    createdAt: now,
    expiresAt: now + SESSION_TTL_MS,
    deviceLabel: String(deviceLabel || '').slice(0, 80),
  };
  await writeJson(`sessions/${session.id}.json`, session);
  await writeJson(CURRENT_SESSION_KEY, { sid: session.id });
  return session;
}

function dashboardTokenMatches(provided) {
  const expected = Buffer.from(DASHBOARD_TOKEN);
  const actual = Buffer.from(provided || '');
  return actual.length === expected.length && crypto.timingSafeEqual(actual, expected);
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

// Dashboard asks for the current session. No pairing code: if the owner app has
// already opened a session, the viewer attaches to it immediately.
app.post('/api/pair', asyncHandler(async (req, res) => {
  const session = await currentSession();
  if (!session || session.status !== 'active') {
    return res.status(409).json({ error: 'Pemilik belum terhubung' });
  }
  const active = await openSession('');
  res.json({
    sessionId: active.id,
    code: '',
    viewerToken: signToken(active.id, 'viewer'),
    expiresAt: active.expiresAt,
  });
}));

// Called automatically by the owner app on launch. Creates or reuses the single
// active session and returns a fresh owner token. A code is still accepted for
// compatibility with older installs.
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
    legacy.deviceLabel = String(body.deviceLabel || '').slice(0, 80);
    await writeJson(`sessions/${legacy.id}.json`, legacy);
    await writeJson(CURRENT_SESSION_KEY, { sid: legacy.id });
    return res.json({ sessionId: legacy.id, ownerToken: signToken(legacy.id, 'owner') });
  }

  const session = await openSession(body.deviceLabel);
  res.json({ sessionId: session.id, ownerToken: signToken(session.id, 'owner') });
}));

app.get('/api/session', auth(), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  const pointer = await readJson(CURRENT_SESSION_KEY);
  res.json({
    status: session.status,
    expiresAt: session.expiresAt,
    deviceLabel: session.deviceLabel,
    ownerOnline: owners.has(session.id),
    current: !!pointer && pointer.sid === req.sid,
  });
}));

// Owner keeps the session alive while the app is running. Without this, a
// locked phone would reconnect with an expired token and look "offline".
app.post('/api/session/refresh', auth('owner'), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  if (session.status !== 'active') return res.status(403).json({ error: 'Sesi tidak aktif' });

  const maxExpiresAt = (session.createdAt || Date.now()) + MAX_SESSION_MS;
  const extended = Math.min(Date.now() + SESSION_TTL_MS, maxExpiresAt);
  session.expiresAt = Math.max(session.expiresAt || 0, extended);
  await writeJson(`sessions/${session.id}.json`, session);
  res.json({
    status: session.status,
    expiresAt: session.expiresAt,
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
        if (!session || session.status !== 'active' || Date.now() > session.expiresAt) {
          send(ws, { type: 'error', error: 'Sesi tidak aktif' });
          ws.close();
          return;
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
      send(owner, {
        type: msg.type,
        relayId,
        id: msg.id,
        fileId: msg.fileId || '',
      });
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
