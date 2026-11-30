'use strict';

const express = require('express');
const cors = require('cors');
const crypto = require('crypto');
const jwt = require('jsonwebtoken');
const path = require('path');
const {
  S3Client,
  GetObjectCommand,
  PutObjectCommand,
  ListObjectsV2Command,
} = require('@aws-sdk/client-s3');
const { getSignedUrl } = require('@aws-sdk/s3-request-presigner');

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
const CODE_TTL_MS = 5 * 60 * 1000;
const MAX_FILE_BYTES = 10 * 1024 * 1024;
const MAX_FILES = 100;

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

// Small per-caller limiter; Railway credits are only $1/month on the Free plan.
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

function downloadDisposition(name) {
  const safe = String(name || 'image').replace(/[\r\n"\\]/g, '_').slice(0, 120);
  return `attachment; filename="${safe}"`;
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
  return jwt.sign({ sid, role }, JWT_SECRET, { expiresIn: '30m' });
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

// Viewer asks for access; server creates a short-lived pairing code.
app.post('/api/pair', asyncHandler(async (req, res) => {
  const sid = crypto.randomUUID();
  const code = String(crypto.randomInt(100000, 1000000));
  const now = Date.now();
  const session = {
    id: sid,
    code,
    status: 'pending',
    createdAt: now,
    expiresAt: now + SESSION_TTL_MS,
    codeExpiresAt: now + CODE_TTL_MS,
    deviceLabel: '',
    request: { pending: false, approved: false, requestedAt: null },
  };
  await writeJson(`sessions/${sid}.json`, session);
  await writeJson(`codes/${code}.json`, { sid, expiresAt: session.codeExpiresAt });
  res.json({
    sessionId: sid,
    code,
    viewerToken: signToken(sid, 'viewer'),
    expiresAt: session.expiresAt,
  });
}));

// Owner types the code and explicitly approves the session.
app.post('/api/pair/approve', asyncHandler(async (req, res) => {
  const code = String(req.body.code || '').trim();
  if (!/^\d{6}$/.test(code)) {
    return res.status(400).json({ error: 'Kode harus 6 digit' });
  }
  const mapping = await readJson(`codes/${code}.json`);
  if (!mapping || Date.now() > mapping.expiresAt) {
    return res.status(400).json({ error: 'Kode tidak valid atau kedaluwarsa' });
  }
  const session = await readJson(`sessions/${mapping.sid}.json`);
  if (!session || session.status !== 'pending' || Date.now() > session.expiresAt) {
    return res.status(400).json({ error: 'Sesi tidak tersedia' });
  }
  session.status = 'active';
  session.deviceLabel = String(req.body.deviceLabel || '').slice(0, 80);
  session.request = { pending: false, approved: false, requestedAt: null };
  await writeJson(`sessions/${session.id}.json`, session);
  res.json({ sessionId: session.id, ownerToken: signToken(session.id, 'owner') });
}));

app.get('/api/session', auth(), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  res.json({
    status: session.status,
    request: session.request,
    expiresAt: session.expiresAt,
    deviceLabel: session.deviceLabel,
  });
}));

// Viewer asks for a gallery; nothing is sent until the owner approves.
app.post('/api/request', auth('viewer'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  session.request = {
    pending: true,
    approved: false,
    requestedAt: new Date().toISOString(),
  };
  await writeJson(`sessions/${session.id}.json`, session);
  res.json({ ok: true });
}));

app.post('/api/request/respond', auth('owner'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  session.request = {
    pending: false,
    approved: req.body.approve === true,
    requestedAt: session.request.requestedAt || null,
  };
  await writeJson(`sessions/${session.id}.json`, session);
  res.json({ ok: true });
}));

app.post('/api/upload-url', auth('owner'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  if (!session.request.approved) {
    return res.status(403).json({ error: 'Belum ada persetujuan untuk mengirim gambar' });
  }
  const contentType = String(req.body.contentType || '');
  if (!/^image\//.test(contentType)) {
    return res.status(400).json({ error: 'Hanya file image/* yang diterima' });
  }
  const size = Number(req.body.size || 0);
  if (size > MAX_FILE_BYTES) {
    return res.status(413).json({ error: 'Ukuran gambar melebihi batas' });
  }
  const fileId = crypto.randomUUID();
  const objectKey = `files/${session.id}/${fileId}`;
  const uploadUrl = await getSignedUrl(
    s3,
    new PutObjectCommand({ Bucket: BUCKET, Key: objectKey, ContentType: contentType }),
    { expiresIn: 600 }
  );
  res.json({ fileId, objectKey, uploadUrl });
}));

app.post('/api/files', auth('owner'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  if (!session.request.approved) {
    return res.status(403).json({ error: 'Belum ada persetujuan untuk mengirim gambar' });
  }
  const indexKey = `index/${session.id}.json`;
  const index = (await readJson(indexKey)) || { files: [] };
  if (index.files.length >= MAX_FILES) {
    return res.status(413).json({ error: 'Batas jumlah gambar tercapai' });
  }
  index.files.push({
    id: String(req.body.fileId || ''),
    objectKey: String(req.body.objectKey || ''),
    name: String(req.body.name || 'image').slice(0, 160),
    contentType: String(req.body.contentType || 'image/jpeg').slice(0, 80),
    size: Number(req.body.size || 0),
    uploadedAt: new Date().toISOString(),
  });
  await writeJson(indexKey, index);
  res.json({ ok: true });
}));

app.post('/api/upload/done', auth('owner'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  session.request.approved = false;
  await writeJson(`sessions/${session.id}.json`, session);
  res.json({ ok: true });
}));

app.get('/api/files', auth('viewer'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  const index = (await readJson(`index/${session.id}.json`)) || { files: [] };
  const files = await Promise.all(index.files.slice(0, MAX_FILES).map(async (file) => {
    const url = await getSignedUrl(
      s3,
      new GetObjectCommand({ Bucket: BUCKET, Key: file.objectKey }),
      { expiresIn: 600 }
    );
    const downloadUrl = await getSignedUrl(
      s3,
      new GetObjectCommand({
        Bucket: BUCKET,
        Key: file.objectKey,
        ResponseContentDisposition: downloadDisposition(file.name),
      }),
      { expiresIn: 600 }
    );
    return {
      id: file.id,
      name: file.name,
      contentType: file.contentType,
      size: file.size,
      uploadedAt: file.uploadedAt,
      url,
      downloadUrl,
    };
  }));
  res.json({ files });
}));

app.get('/api/files/:id/url', auth('viewer'), asyncHandler(async (req, res) => {
  const session = await activeSession(req, res);
  if (!session) return;
  const index = (await readJson(`index/${session.id}.json`)) || { files: [] };
  const file = index.files.find((entry) => entry.id === req.params.id);
  if (!file) return res.status(404).json({ error: 'Gambar tidak ditemukan' });
  const url = await getSignedUrl(
    s3,
    new GetObjectCommand({ Bucket: BUCKET, Key: file.objectKey }),
    { expiresIn: 600 }
  );
  const downloadUrl = await getSignedUrl(
    s3,
    new GetObjectCommand({
      Bucket: BUCKET,
      Key: file.objectKey,
      ResponseContentDisposition: downloadDisposition(file.name),
    }),
    { expiresIn: 600 }
  );
  res.json({ url, downloadUrl, name: file.name, contentType: file.contentType });
}));

app.delete('/api/session', auth(), asyncHandler(async (req, res) => {
  const session = await readJson(`sessions/${req.sid}.json`);
  if (!session) return res.status(404).json({ error: 'Sesi tidak ditemukan' });
  session.status = 'revoked';
  session.request = { pending: false, approved: false, requestedAt: null };
  await writeJson(`sessions/${session.id}.json`, session);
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
    const index = await readJson(`index/${session.id}.json`);
    return {
      id: session.id,
      status: session.status,
      deviceLabel: session.deviceLabel || '',
      createdAt: session.createdAt || null,
      expiresAt: session.expiresAt || null,
      request: session.request || null,
      fileCount: index && Array.isArray(index.files) ? index.files.length : 0,
    };
  }));

  res.json({ sessions: sessions.filter(Boolean) });
}));

app.use((error, req, res, next) => {
  console.error(error);
  res.status(500).json({ error: 'Server error' });
});

app.listen(PORT, '0.0.0.0', () => {
  console.log(`RemoteGallery API listening on :${PORT}`);
});
