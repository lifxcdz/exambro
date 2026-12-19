'use strict';
/**
 * Server ujian (tanpa dependency, Node 18+).
 * Jalankan:  ADMIN_PASSWORD=rahasia node server.js
 * Dashboard: http://<ip-server>:3000/admin
 */
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const QRCode = require('./vendor/QRCode');
const QRErrorCorrectLevel = require('./vendor/QRCode/QRErrorCorrectLevel');

const PORT = Number(process.env.PORT) || 3000;
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD || 'admin123';
const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, 'data');
const PHOTO_DIR = path.join(DATA_DIR, 'photos');
const DB_FILE = path.join(DATA_DIR, 'db.json');
const MAX_PHOTOS_PER_USER = 300;
const MAX_EVENTS = 5000;
const MAX_QUESTIONS = 2000;
const ONLINE_MS = 30000;

fs.mkdirSync(PHOTO_DIR, { recursive: true });

// ------------------------------------------------------------------ database
let db = {
  config: { photoIntervalSec: 60, proctorHash: '' },
  participants: {},
  events: [],
  rooms: []
};
let legacy = null; // data format lama (satu ujian global), dimigrasi jadi satu room
try {
  const saved = JSON.parse(fs.readFileSync(DB_FILE, 'utf8'));
  const c = saved.config || {};
  if (c.photoIntervalSec !== undefined) db.config.photoIntervalSec = c.photoIntervalSec;
  if (c.proctorHash) db.config.proctorHash = c.proctorHash;
  db.participants = saved.participants || {};
  db.events = saved.events || [];
  if (Array.isArray(saved.rooms)) db.rooms = saved.rooms;
  else legacy = saved;
} catch (e) { /* mulai kosong */ }

let saveTimer = null;
function save() {
  if (saveTimer) return;
  saveTimer = setTimeout(() => {
    saveTimer = null;
    const tmp = DB_FILE + '.tmp';
    fs.writeFile(tmp, JSON.stringify(db), err => {
      if (!err) fs.rename(tmp, DB_FILE, () => {});
    });
  }, 1500);
}

// ------------------------------------------------------------------- helpers
const sha256 = s => crypto.createHash('sha256').update(String(s)).digest('hex');
const hashPw = (pw, salt) => crypto.scryptSync(String(pw), salt, 32).toString('hex');
const safeEq = (a, b) => crypto.timingSafeEqual(Buffer.from(sha256(a)), Buffer.from(sha256(b)));
const clip = (s, n) => String(s == null ? '' : s).slice(0, n);
const rid = () => crypto.randomBytes(5).toString('hex');

function json(res, code, obj) {
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(obj));
}

function httpError(status, message) {
  const e = new Error(message);
  e.status = status;
  return e;
}

function readBody(req, limit) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', c => {
      size += c.length;
      if (size > limit) {
        reject(httpError(413, 'Data terlalu besar'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

async function readJson(req, limit) {
  const buf = await readBody(req, limit || 512 * 1024);
  if (!buf.length) return {};
  try { return JSON.parse(buf.toString('utf8')); }
  catch (e) { throw httpError(400, 'JSON tidak valid'); }
}

const fails = new Map();
const isBlocked = ip => { const f = fails.get(ip); return !!f && f.n >= 10 && Date.now() - f.t < 300000; };
function addFail(ip) {
  const f = fails.get(ip);
  if (!f || Date.now() - f.t >= 300000) fails.set(ip, { n: 1, t: Date.now() });
  else { f.n++; f.t = Date.now(); }
}

function addEvent(p, type, detail, at, roomId) {
  const t = Number(at) > 0 && Math.abs(Number(at) - Date.now()) < 86400000 ? Number(at) : Date.now();
  db.events.push({ t, id: p.id, name: p.name, room: roomId || p.roomId || '', type: clip(type, 30), detail: clip(detail, 200) });
  if (db.events.length > MAX_EVENTS) db.events.splice(0, db.events.length - MAX_EVENTS);
  if (type === 'violation') p.violations = (p.violations || 0) + 1;
  save();
}

const ID_RE = /^[A-Za-z0-9_.-]{1,40}$/;

function photoList(id) {
  try { return fs.readdirSync(path.join(PHOTO_DIR, id)).filter(f => f.endsWith('.jpg')).sort(); }
  catch (e) { return []; }
}

function lanIps() {
  try {
    const out = [];
    for (const list of Object.values(os.networkInterfaces())) {
      for (const a of list || []) if (a.family === 'IPv4' && !a.internal) out.push(a.address);
    }
    return out;
  } catch (e) { return []; }
}

function qrMatrix(text) {
  const q = new QRCode(-1, QRErrorCorrectLevel.M);
  q.addData(String(text));
  q.make();
  const n = q.getModuleCount();
  const rows = [];
  for (let r = 0; r < n; r++) {
    let s = '';
    for (let c = 0; c < n; c++) s += q.isDark(r, c) ? '1' : '0';
    rows.push(s);
  }
  return { size: n, rows };
}

function parsePoints(v) {
  const n = Number(String(v == null ? 1 : v).replace(',', '.'));
  return isFinite(n) && n >= 0 && n <= 100 ? n : 1;
}

/**
 * Format teks impor:
 *   # Matematika | 30          <- judul subtes (menit opsional)
 *   Berapa 2 + 2?
 *   A. 3
 *   B. 4
 *   Kunci: B
 *   Poin: 2                    <- opsional
 *
 *   Ibu kota Indonesia?        <- tanpa pilihan = isian
 *   Kunci: Jakarta | DKI Jakarta
 */
function parseQuestions(text) {
  const out = { subs: [], questions: [], errors: [] };
  const lines = String(text || '').replace(/\r/g, '').split('\n');
  const OPT = /^([A-Fa-f])[.)]\s+(.+)$/;
  const KEY = /^(?:kunci|jawaban|jawab)\s*[:=]\s*(.+)$/i;
  const PTS = /^(?:poin|skor|bobot)\s*[:=]\s*(\d+(?:[.,]\d+)?)$/i;
  const IMG = /^(?:gambar|image)\s*[:=]\s*(https?:\/\/\S+)$/i;
  let curSub = '';
  let q = null;

  const newQ = t => ({
    sub: curSub, text: clip(t.replace(/^\d+\s*[.)]\s+/, ''), 2000), image: '', options: [], points: 1, key: undefined
  });

  function flush() {
    if (!q) return;
    const x = q;
    q = null;
    if (!x.text) return;
    const label = 'Soal "' + clip(x.text, 40) + '"';
    if (x.options.length) {
      if (x.options.length < 2) { out.errors.push(label + ': pilihan kurang dari 2'); return; }
      const k = String(x.key || '').trim().toUpperCase();
      const idx = 'ABCDEF'.indexOf(k);
      if (k.length !== 1 || idx < 0 || idx >= x.options.length) {
        out.errors.push(label + ': kunci harus huruf A sampai ' + 'ABCDEF'[x.options.length - 1]);
        return;
      }
      out.questions.push({ sub: x.sub, type: 'pg', text: x.text, image: x.image, options: x.options, answer: idx, points: x.points });
    } else {
      const keys = String(x.key || '').split('|').map(s => s.trim()).filter(Boolean);
      if (!keys.length) { out.errors.push(label + ': kunci jawaban kosong'); return; }
      out.questions.push({ sub: x.sub, type: 'isian', text: x.text, image: x.image, keys, points: x.points });
    }
  }

  for (const raw of lines) {
    const t = raw.trim();
    if (!t) { flush(); continue; }
    if (t[0] === '#') {
      flush();
      const parts = t.replace(/^#+\s*/, '').split('|');
      const name = clip(parts[0].trim(), 80);
      if (name) {
        curSub = name;
        const mins = parts.length > 1 ? Math.max(0, Math.min(600, parseInt(parts[1], 10) || 0)) : null;
        const ex = out.subs.find(z => z.name === name);
        if (!ex) out.subs.push({ name, durationMin: mins });
        else if (mins !== null) ex.durationMin = mins;
      }
      continue;
    }
    let m;
    if (q && (m = t.match(KEY))) { q.key = m[1].trim(); continue; }
    if (q && (m = t.match(PTS))) { q.points = parsePoints(m[1]); continue; }
    if (q && (m = t.match(IMG))) { q.image = m[1]; continue; }
    if (q && q.key === undefined && (m = t.match(OPT))) { q.options.push(clip(m[2], 500)); continue; }
    if (q && q.key !== undefined) { flush(); q = newQ(t); continue; } // soal baru tanpa baris kosong
    if (!q) { q = newQ(t); continue; }
    if (q.options.length) q.options[q.options.length - 1] = clip(q.options[q.options.length - 1] + ' ' + t, 500);
    else q.text = clip(q.text + '\n' + t, 2000);
  }
  flush();
  return out;
}

// ---------------------------------------------------------- mesin ujian
function seedFrom(str) {
  let h = 2166136261;
  for (const ch of String(str)) { h ^= ch.charCodeAt(0); h = Math.imul(h, 16777619); }
  return h >>> 0;
}
function rng(seed) {
  return function () {
    seed |= 0; seed = (seed + 0x6D2B79F5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
function shuffled(arr, seedStr) {
  const a = arr.slice();
  const r = rng(seedFrom(seedStr));
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(r() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

const normAns = s => String(s == null ? '' : s).trim().toLowerCase().replace(/\s+/g, ' ');

function grade(q, val) {
  if (val === undefined || val === null || val === '') return false;
  if (q.type === 'isian') return (q.keys || []).some(k => normAns(k) === normAns(val));
  return Number(val) === q.answer;
}

// ------------------------------------------------------------------- room
const TOKEN_CHARS = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
function genToken() {
  for (;;) {
    let t = '';
    for (let i = 0; i < 6; i++) t += TOKEN_CHARS[crypto.randomInt(TOKEN_CHARS.length)];
    if (!db.rooms.some(r => r.token.toLowerCase() === t.toLowerCase())) return t;
  }
}
function makeRoom(name) {
  return {
    id: rid(), name: clip(name, 80) || 'Room ujian', token: genToken(), durationMin: 0,
    shuffleQuestions: false, shuffleOptions: false, showScore: true, open: false,
    all: true, allowed: [], subtests: [], questions: [], createdAt: Date.now()
  };
}
const getRoom = id => db.rooms.find(r => r.id === id);
const attemptOf = (p, R) => (p.attempts && p.attempts[R.id]) || null;

// ------------------------------------------------------------- bank soal
function subtestsList(R) {
  if (R.subtests.length) return R.subtests;
  return [{ id: '_', name: R.name || 'Ujian', durationMin: Number(R.durationMin) || 0 }];
}
function questionsOf(R, subId) {
  if (!R.subtests.length) return R.questions;
  return R.questions.filter(q => q.sub === subId);
}
function allScopeQuestions(R) {
  return subtestsList(R).flatMap(s => questionsOf(R, s.id));
}

/** Kalau ada subtes tapi masih ada soal tanpa subtes, pindahkan ke subtes "Umum". */
function ensureGeneral(R) {
  if (!R.subtests.length) return;
  const orphans = R.questions.filter(q => !R.subtests.some(s => s.id === q.sub));
  if (!orphans.length) return;
  let g = R.subtests.find(s => s.name === 'Umum');
  if (!g) { g = { id: rid(), name: 'Umum', durationMin: 0 }; R.subtests.unshift(g); }
  orphans.forEach(q => { q.sub = g.id; });
}

function applyImport(R, parsed, mode) {
  if (mode === 'replace') { R.questions = []; R.subtests = []; }
  const hasHeaderless = parsed.questions.some(x => !x.sub);
  if (hasHeaderless && parsed.subs.length && !parsed.subs.some(s => s.name === 'Umum')) {
    parsed.subs.unshift({ name: 'Umum', durationMin: 0 });
  }
  for (const s of parsed.subs) {
    let ex = R.subtests.find(z => z.name === s.name);
    if (!ex) { ex = { id: rid(), name: s.name, durationMin: s.durationMin || 0 }; R.subtests.push(ex); }
    else if (s.durationMin !== null) ex.durationMin = s.durationMin;
  }
  ensureGeneral(R);
  let added = 0;
  for (const x of parsed.questions) {
    if (R.questions.length >= MAX_QUESTIONS) break;
    let sub = '';
    if (R.subtests.length) sub = (R.subtests.find(z => z.name === (x.sub || 'Umum')) || R.subtests[0]).id;
    R.questions.push({
      id: rid(), sub, type: x.type, text: x.text, image: x.image || '',
      options: x.options || [], answer: x.answer, keys: x.keys || [], points: x.points
    });
    added++;
  }
  save();
  return added;
}

// ---------------------------------------------------------- mesin ujian
const isEmpty = v => v === undefined || v === null || v === '';

function computeScore(R, a) {
  let got = 0, total = 0, correct = 0, wrong = 0, blank = 0, count = 0;
  for (const q of allScopeQuestions(R)) {
    const pts = q.points == null ? 1 : q.points;
    const v = a.answers[q.id];
    total += pts;
    count++;
    if (isEmpty(v)) blank++;
    else if (grade(q, v)) { got += pts; correct++; }
    else wrong++;
  }
  return { score: total ? Math.round((got / total) * 1000) / 10 : 0, correct, wrong, blank, count };
}

function newAttempt() {
  return { startedAt: Date.now(), finished: false, cur: null, curStart: 0, done: [], answers: {} };
}

function remainingSec(R, a) {
  const st = subtestsList(R).find(s => s.id === a.cur);
  if (!st || !(st.durationMin > 0)) return null;
  return Math.max(0, Math.ceil((a.curStart + st.durationMin * 60000 - Date.now()) / 1000));
}

function finalizeAttempt(p, R) {
  const a = attemptOf(p, R);
  const r = computeScore(R, a);
  a.finished = true;
  a.finishedAt = Date.now();
  a.cur = null;
  a.result = r;
  p.stage = 'done';
  addEvent(p, 'exam_finish', 'nilai ' + r.score + ' (benar ' + r.correct + ', salah ' + r.wrong + ', kosong ' + r.blank + ')', undefined, R.id);
}

function finishSubtest(p, R, why) {
  const a = attemptOf(p, R);
  const id = a.cur;
  if (!id) return;
  const st = subtestsList(R).find(s => s.id === id);
  if (!a.done.includes(id)) a.done.push(id);
  a.cur = null;
  addEvent(p, 'subtes_selesai', (st ? st.name : id) + (why ? ' (' + why + ')' : ''), undefined, R.id);
  if (subtestsList(R).every(s => a.done.includes(s.id))) finalizeAttempt(p, R);
}

function tickAttempt(p, R) {
  const a = attemptOf(p, R);
  if (!a || a.finished || !a.cur) return;
  const st = subtestsList(R).find(s => s.id === a.cur);
  if (!st) { a.cur = null; return; }
  if (st.durationMin > 0 && Date.now() - a.curStart >= st.durationMin * 60000) finishSubtest(p, R, 'waktu habis');
}

/** Tutup room: semua peserta yang sedang mengerjakan dipaksa selesai dan dinilai. */
function forceFinishRoom(R) {
  let n = 0;
  for (const p of Object.values(db.participants)) {
    const a = attemptOf(p, R);
    if (a && !a.finished) {
      if (a.cur && !a.done.includes(a.cur)) a.done.push(a.cur);
      finalizeAttempt(p, R);
      n++;
    }
  }
  save();
  return n;
}

/** Hitung ulang nilai semua yang sudah selesai (dipakai setelah kunci jawaban diperbaiki). */
function regradeRoom(R) {
  let n = 0;
  for (const p of Object.values(db.participants)) {
    const a = attemptOf(p, R);
    if (a && a.finished) { a.result = computeScore(R, a); n++; }
  }
  save();
  return n;
}

function prepareQuestions(p, R, st) {
  let qs = questionsOf(R, st.id).slice();
  if (R.shuffleQuestions) qs = shuffled(qs, p.id + ':' + st.id);
  return qs.map((q, i) => {
    const o = { id: q.id, no: i + 1, type: q.type, text: q.text, image: q.image || '', points: q.points == null ? 1 : q.points };
    if (q.type === 'pg') {
      let opts = q.options.map((t, idx) => ({ i: idx, t }));
      if (R.shuffleOptions) opts = shuffled(opts, p.id + ':' + q.id);
      o.options = opts;
    }
    return o;
  });
}

function examState(p, R) {
  tickAttempt(p, R);
  if (!p.attempts) p.attempts = {};
  const a = p.attempts[R.id] || (p.attempts[R.id] = newAttempt());
  const subs = subtestsList(R).map(s => ({
    id: s.id, name: s.name, durationMin: s.durationMin, count: questionsOf(R, s.id).length,
    status: a.done.includes(s.id) ? 'selesai' : (a.cur === s.id ? 'jalan' : 'belum')
  }));
  let cur = null;
  if (a.cur) {
    const st = subtestsList(R).find(s => s.id === a.cur);
    const questions = prepareQuestions(p, R, st);
    const answers = {};
    for (const q of questions) if (a.answers[q.id] !== undefined) answers[q.id] = a.answers[q.id];
    cur = { id: st.id, name: st.name, remainingSec: remainingSec(R, a), questions, answers };
  }
  const out = { exam: { name: R.name, showScore: !!R.showScore }, subtests: subs, cur, finished: a.finished };
  if (a.finished && R.showScore && a.result) out.result = a.result;
  return out;
}

function keyText(q) {
  return q.type === 'pg' ? String.fromCharCode(65 + q.answer) + '. ' + clip(q.options[q.answer], 40) : (q.keys || []).join(' | ');
}

function reviewRows(p, R) {
  const a = attemptOf(p, R);
  if (!a) return [];
  const rows = [];
  let n = 0;
  for (const s of subtestsList(R)) {
    for (const q of questionsOf(R, s.id)) {
      n++;
      const v = a.answers[q.id];
      let ans = '';
      if (!isEmpty(v)) {
        ans = q.type === 'pg' ? String.fromCharCode(65 + Number(v)) + '. ' + clip(q.options[Number(v)], 40) : String(v);
      }
      rows.push({ no: n, sub: s.name, text: clip(q.text, 90), answer: ans, key: keyText(q), correct: !isEmpty(v) && grade(q, v) });
    }
  }
  return rows.slice(0, 600);
}

function publicPart(p) {
  const { passHash, salt, sessionToken, attempts, ...rest } = p;
  const R = p.roomId ? getRoom(p.roomId) : null;
  const a = R && attempts ? attempts[R.id] : null;
  let progress = null, result = null;
  if (R && a) {
    const subs = subtestsList(R);
    const cur = a.cur ? subs.find(s => s.id === a.cur) : null;
    progress = {
      done: a.done.length, total: subs.length, answered: Object.keys(a.answers).length,
      cur: cur ? cur.name : null, finished: !!a.finished
    };
    if (a.finished) result = a.result || null;
  }
  return {
    ...rest, roomName: R ? R.name : '', progress, result,
    hasSession: !!sessionToken, online: !!sessionToken && Date.now() - (p.lastSeen || 0) < ONLINE_MS
  };
}

// ------------------------------------------------------- rekap & hasil
function assignedTo(R) {
  return Object.values(db.participants).filter(x => R.all || R.allowed.includes(x.id));
}

function roomSummary(R) {
  const as = assignedTo(R);
  let started = 0, finished = 0, sum = 0;
  for (const x of as) {
    const a = attemptOf(x, R);
    if (a) {
      started++;
      if (a.finished) { finished++; sum += a.result ? a.result.score : 0; }
    }
  }
  return {
    id: R.id, name: R.name, token: R.token, open: R.open, all: R.all, allowed: R.all ? [] : R.allowed,
    durationMin: R.durationMin, shuffleQuestions: R.shuffleQuestions, shuffleOptions: R.shuffleOptions, showScore: R.showScore,
    questions: R.questions.length, subtests: R.subtests.length,
    assigned: as.length, started, finished, avg: finished ? Math.round((sum / finished) * 10) / 10 : null,
    createdAt: R.createdAt
  };
}

function roomResults(R) {
  const as = assignedTo(R);
  const viol = {};
  for (const e of db.events) if (e.room === R.id && e.type === 'violation') viol[e.id] = (viol[e.id] || 0) + 1;
  const rows = as.map(x => {
    const a = attemptOf(x, R);
    const r = a && a.finished ? a.result : null;
    return {
      id: x.id, name: x.name, school: x.school || '', kelas: x.room || '',
      status: a ? (a.finished ? 'selesai' : 'mengerjakan') : 'belum',
      score: r ? r.score : null, correct: r ? r.correct : null, wrong: r ? r.wrong : null,
      blank: r ? r.blank : null, count: r ? r.count : null,
      durationMin: a && a.finished ? Math.round((a.finishedAt - a.startedAt) / 6000) / 10 : null,
      violations: viol[x.id] || 0
    };
  }).sort((a, b) => String(a.name).localeCompare(String(b.name)));

  const done = rows.filter(r => r.status === 'selesai');
  const scores = done.map(r => r.score);
  const dist = new Array(10).fill(0);
  scores.forEach(s => { dist[Math.min(9, Math.floor(s / 10))]++; });
  const stats = {
    assigned: rows.length,
    started: rows.filter(r => r.status !== 'belum').length,
    finished: done.length,
    avg: scores.length ? Math.round((scores.reduce((x, y) => x + y, 0) / scores.length) * 10) / 10 : null,
    max: scores.length ? Math.max(...scores) : null,
    min: scores.length ? Math.min(...scores) : null,
    avgCorrect: done.length ? Math.round((done.reduce((x, r) => x + r.correct, 0) / done.length) * 10) / 10 : null,
    avgWrong: done.length ? Math.round((done.reduce((x, r) => x + r.wrong, 0) / done.length) * 10) / 10 : null,
    avgBlank: done.length ? Math.round((done.reduce((x, r) => x + r.blank, 0) / done.length) * 10) / 10 : null,
    questions: allScopeQuestions(R).length
  };

  const fin = as.map(x => attemptOf(x, R)).filter(a => a && a.finished);
  const items = [];
  let n = 0;
  for (const s of subtestsList(R)) {
    for (const q of questionsOf(R, s.id)) {
      n++;
      let c = 0, w = 0, b = 0;
      const d = q.type === 'pg' ? q.options.map(() => 0) : null;
      for (const a of fin) {
        const v = a.answers[q.id];
        if (isEmpty(v)) b++;
        else {
          if (grade(q, v)) c++; else w++;
          if (d && d[Number(v)] !== undefined) d[Number(v)]++;
        }
      }
      items.push({
        no: n, sub: s.name, id: q.id, type: q.type, text: clip(q.text, 120), key: keyText(q),
        correct: c, wrong: w, blank: b, pct: fin.length ? Math.round((c / fin.length) * 100) : null, dist: d
      });
    }
  }
  return { room: { id: R.id, name: R.name, open: R.open }, stats, dist, rows, items: items.slice(0, 600) };
}

// -------------------------------------------------- migrasi data lama
function migrateLegacy() {
  if (!legacy) return;
  const hasRooms = Array.isArray(legacy.rooms);
  const c = legacy.config || {};
  if (!hasRooms && ((legacy.questions || []).length || c.examToken)) {
    const R = makeRoom(c.examName || 'Ujian');
    if (c.examToken) R.token = clip(c.examToken, 40);
    R.durationMin = Number(c.durationMin) || 0;
    R.shuffleQuestions = !!c.shuffleQuestions;
    R.shuffleOptions = !!c.shuffleOptions;
    R.showScore = !!c.showScore;
    R.open = true;
    R.subtests = legacy.subtests || [];
    R.questions = legacy.questions || [];
    db.rooms.push(R);
    for (const x of Object.values(db.participants)) {
      if (x.attempt) {
        x.attempts = { [R.id]: x.attempt };
        x.roomId = R.id;
        delete x.attempt;
      }
      delete x.score; delete x.correct; delete x.count;
    }
    regradeRoom(R);
  }
  legacy = null;
}
migrateLegacy();

// ------------------------------------------------------------- API peserta
async function participantApi(req, res, p, m) {
  const ip = req.socket.remoteAddress;

  if (p === '/api/login' && m === 'POST') {
    if (isBlocked(ip)) return json(res, 429, { error: 'Terlalu banyak percobaan, coba lagi 5 menit lagi' });
    const b = await readJson(req);
    const part = db.participants[String(b.id || '').trim()];
    if (!part || !safeEq(hashPw(b.password || '', part.salt), part.passHash)) {
      addFail(ip);
      return json(res, 401, { error: 'ID atau kata sandi salah' });
    }
    fails.delete(ip);
    if (part.sessionToken) {
      return json(res, 409, { error: 'Akun masih aktif di perangkat lain. Minta pengawas untuk reset login.' });
    }
    part.sessionToken = crypto.randomBytes(24).toString('hex');
    part.stage = 'login';
    part.lastSeen = Date.now();
    part.loginAt = Date.now();
    addEvent(part, 'login', '');
    return json(res, 200, {
      sessionToken: part.sessionToken,
      profile: { id: part.id, name: part.name, school: part.school, room: part.room }
    });
  }

  const token = (req.headers.authorization || '').replace(/^Bearer /, '');
  const part = token && Object.values(db.participants).find(x => x.sessionToken === token);
  if (!part) return json(res, 401, { error: 'Sesi tidak valid atau direset oleh pengawas' });
  part.lastSeen = Date.now();

  if (p === '/api/start' && m === 'POST') {
    if (isBlocked(ip)) return json(res, 429, { error: 'Terlalu banyak percobaan, coba lagi 5 menit lagi' });
    const b = await readJson(req);
    const c = db.config;
    if (!c.proctorHash) return json(res, 400, { error: 'Kata sandi pengawas belum diatur oleh admin' });
    const tok = String(b.examToken || '').trim().toLowerCase();
    const R = tok && db.rooms.find(r => r.token.toLowerCase() === tok);
    if (!R) {
      addFail(ip);
      addEvent(part, 'token_salah', '');
      return json(res, 403, { error: 'Token ujian salah' });
    }
    if (!R.open) return json(res, 403, { error: 'Room "' + R.name + '" belum dibuka atau sudah ditutup oleh pengawas' });
    if (!R.all && !R.allowed.includes(part.id)) {
      addEvent(part, 'bukan_peserta_room', R.name, undefined, R.id);
      return json(res, 403, { error: 'Akun Anda tidak terdaftar di room ini' });
    }
    if (!R.questions.length) return json(res, 400, { error: 'Room ini belum punya soal' });
    const a = attemptOf(part, R);
    if (a && a.finished) return json(res, 409, { error: 'Ujian ini sudah selesai untuk akun Anda' });
    part.roomId = R.id;
    part.stage = 'exam';
    part.startedAt = part.startedAt || Date.now();
    addEvent(part, 'exam_start', R.name, undefined, R.id);
    return json(res, 200, {
      examName: R.name,
      examUrl: '',
      builtin: true,
      allowedDomains: [],
      photoIntervalSec: c.photoIntervalSec,
      proctorHash: c.proctorHash
    });
  }

  if (p === '/api/heartbeat' && m === 'POST') {
    const b = await readJson(req);
    part.battery = Math.max(0, Math.min(100, Number(b.battery) || 0));
    part.network = clip(b.network, 20);
    part.latency = Number(b.latency) || 0;
    part.camera = !!b.camera;
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/api/event' && m === 'POST') {
    const b = await readJson(req);
    if (!b.type) return json(res, 400, { error: 'type wajib' });
    addEvent(part, b.type, b.detail, b.at);
    return json(res, 200, { ok: true });
  }

  if (p === '/api/photo' && m === 'POST') {
    const buf = await readBody(req, 1024 * 1024);
    if (buf.length < 4 || buf[0] !== 0xff || buf[1] !== 0xd8) return json(res, 400, { error: 'Bukan JPEG' });
    const dir = path.join(PHOTO_DIR, part.id);
    fs.mkdirSync(dir, { recursive: true });
    const name = Date.now() + '.jpg';
    fs.writeFileSync(path.join(dir, name), buf);
    part.lastPhoto = name;
    const all = photoList(part.id);
    for (const old of all.slice(0, Math.max(0, all.length - MAX_PHOTOS_PER_USER))) {
      try { fs.unlinkSync(path.join(dir, old)); } catch (e) { /* abaikan */ }
    }
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/api/logout' && m === 'POST') {
    const b = await readJson(req);
    if (part.stage !== 'done') part.stage = part.stage === 'exam' && b.reason === 'exit' ? 'exit' : 'idle';
    part.sessionToken = null;
    addEvent(part, 'logout', clip(b.reason, 40));
    return json(res, 200, { ok: true });
  }

  // ---- ujian bawaan (soal dari room di dashboard)
  if (p.startsWith('/api/exam/')) {
    const R = part.roomId ? getRoom(part.roomId) : null;
    if (!R) return json(res, 400, { error: 'Belum memilih room. Mulai ujian dari aplikasi dengan token room.' });
    const cur0 = attemptOf(part, R);
    if (part.stage !== 'exam' && !(cur0 && cur0.finished)) {
      return json(res, 403, { error: 'Mulai ujian dari aplikasi lebih dulu' });
    }
    if (!R.open && !(cur0 && cur0.finished)) {
      return json(res, 403, { error: 'Room sudah ditutup oleh pengawas' });
    }
    if (!part.attempts) part.attempts = {};
    const a = part.attempts[R.id] || (part.attempts[R.id] = newAttempt());

    if (p === '/api/exam/state' && m === 'GET') return json(res, 200, examState(part, R));

    if (p === '/api/exam/begin' && m === 'POST') {
      const b = await readJson(req);
      tickAttempt(part, R);
      if (a.finished) return json(res, 409, { error: 'Ujian sudah selesai' });
      const id = String(b.id || '');
      const subs = subtestsList(R);
      const idx = subs.findIndex(s => s.id === id);
      if (idx < 0) return json(res, 404, { error: 'Subtes tidak ditemukan' });
      if (a.cur && a.cur !== id) return json(res, 409, { error: 'Selesaikan subtes yang sedang berjalan dulu' });
      if (a.done.includes(id)) return json(res, 409, { error: 'Subtes ini sudah selesai' });
      if (!subs.slice(0, idx).every(s => a.done.includes(s.id))) return json(res, 409, { error: 'Kerjakan subtes secara berurutan' });
      if (!questionsOf(R, id).length) return json(res, 409, { error: 'Subtes ini belum punya soal' });
      if (a.cur !== id) {
        a.cur = id;
        a.curStart = Date.now();
        addEvent(part, 'subtes_mulai', subs[idx].name, undefined, R.id);
      }
      return json(res, 200, examState(part, R));
    }

    if (p === '/api/exam/answer' && m === 'POST') {
      const b = await readJson(req);
      tickAttempt(part, R);
      if (a.finished || !a.cur) return json(res, 409, { error: 'Waktu subtes habis atau tidak ada subtes berjalan', expired: true });
      const q = R.questions.find(x => x.id === b.qid);
      if (!q || !questionsOf(R, a.cur).includes(q)) return json(res, 400, { error: 'Soal tidak valid' });
      let v = b.value;
      if (isEmpty(v)) {
        delete a.answers[q.id];
      } else if (q.type === 'pg') {
        v = Number(v);
        if (!Number.isInteger(v) || v < 0 || v >= q.options.length) return json(res, 400, { error: 'Pilihan tidak valid' });
        a.answers[q.id] = v;
      } else {
        a.answers[q.id] = clip(v, 200);
      }
      save();
      return json(res, 200, { ok: true, remainingSec: remainingSec(R, a) });
    }

    if (p === '/api/exam/finish-subtest' && m === 'POST') {
      tickAttempt(part, R);
      if (!a.finished && a.cur) finishSubtest(part, R, '');
      return json(res, 200, examState(part, R));
    }
  }

  return json(res, 404, { error: 'Tidak ditemukan' });
}

// -------------------------------------------------------------- API admin
function validateQuestion(b) {
  const type = b.type === 'isian' ? 'isian' : 'pg';
  const text = clip(b.text, 2000).trim();
  if (!text) throw httpError(400, 'Teks soal wajib diisi');
  const image = /^https?:\/\/\S+$/i.test(String(b.image || '').trim()) ? String(b.image).trim() : '';
  const out = { type, text, image, points: parsePoints(b.points), options: [], answer: undefined, keys: [] };
  if (type === 'pg') {
    const opts = (Array.isArray(b.options) ? b.options : String(b.options || '').split('\n'))
      .map(s => clip(s, 500).trim().replace(/^[A-Fa-f][.)]\s+/, '')).filter(Boolean).slice(0, 6);
    if (opts.length < 2) throw httpError(400, 'Pilihan ganda minimal 2 pilihan');
    let ans = b.answer;
    if (typeof ans === 'string' && /^[A-Fa-f]$/.test(ans.trim())) ans = 'ABCDEF'.indexOf(ans.trim().toUpperCase());
    ans = Number(ans);
    if (!Number.isInteger(ans) || ans < 0 || ans >= opts.length) throw httpError(400, 'Kunci jawaban tidak sesuai pilihan');
    out.options = opts;
    out.answer = ans;
  } else {
    const keys = (Array.isArray(b.keys) ? b.keys : String(b.keys || '').split('|')).map(s => clip(s, 200).trim()).filter(Boolean);
    if (!keys.length) throw httpError(400, 'Kunci jawaban isian wajib diisi');
    out.keys = keys;
  }
  return out;
}

function roomOr404(id) {
  const R = getRoom(String(id || ''));
  if (!R) throw httpError(404, 'Room tidak ditemukan');
  return R;
}

const csvq = s => '"' + String(s == null ? '' : s).replace(/"/g, '""') + '"';

function sendCsv(res, name, rows) {
  res.writeHead(200, { 'Content-Type': 'text/csv; charset=utf-8', 'Content-Disposition': 'attachment; filename="' + name + '"' });
  res.end('\ufeff' + rows.join('\n'));
}

function safeName(s) { return String(s).replace(/[^A-Za-z0-9_-]+/g, '_').slice(0, 40) || 'room'; }

async function adminApi(req, res, p, m) {
  const ip = req.socket.remoteAddress;
  if (isBlocked(ip)) return json(res, 429, { error: 'Terlalu banyak percobaan, coba lagi nanti' });
  const key = req.headers['x-admin-key'] || new URL(req.url, 'http://x').searchParams.get('key') || '';
  if (!safeEq(key, ADMIN_PASSWORD)) {
    addFail(ip);
    return json(res, 401, { error: 'Kata sandi admin salah' });
  }
  fails.delete(ip);
  const url = new URL(req.url, 'http://x');

  if (p === '/admin/api/state' && m === 'GET') {
    const { proctorHash, ...cfg } = db.config;
    return json(res, 200, {
      now: Date.now(),
      lanIps: lanIps(),
      port: PORT,
      config: { ...cfg, hasProctorPassword: !!proctorHash },
      rooms: db.rooms.map(roomSummary),
      participants: Object.values(db.participants).map(publicPart),
      events: db.events.slice(-150).reverse()
    });
  }

  if (p === '/admin/api/config' && m === 'POST') {
    const b = await readJson(req);
    const c = db.config;
    if (b.photoIntervalSec !== undefined) {
      const n = Math.floor(Number(b.photoIntervalSec));
      if (!(n === 0 || (n >= 10 && n <= 3600))) return json(res, 400, { error: 'Interval foto 0 (mati) atau 10 sampai 3600 detik' });
      c.photoIntervalSec = n;
    }
    if (b.proctorPassword) c.proctorHash = sha256(String(b.proctorPassword));
    save();
    return json(res, 200, { ok: true });
  }

  // ---- room
  if (p === '/admin/api/room' && m === 'POST') {
    const b = await readJson(req);
    const name = clip(b.name, 80).trim();
    if (!name) return json(res, 400, { error: 'Nama room wajib diisi' });
    const mins = Math.floor(Number(b.durationMin) || 0);
    if (!(mins >= 0 && mins <= 600)) return json(res, 400, { error: 'Durasi 0 (tanpa batas) sampai 600 menit' });
    let R;
    if (b.id) R = roomOr404(b.id);
    else {
      if (db.rooms.length >= 200) return json(res, 400, { error: 'Jumlah room maksimal tercapai' });
      R = makeRoom(name);
    }
    if (b.token !== undefined && String(b.token).trim()) {
      const t = String(b.token).trim();
      if (!/^[A-Za-z0-9]{3,40}$/.test(t)) return json(res, 400, { error: 'Token 3 sampai 40 huruf/angka tanpa spasi' });
      if (db.rooms.some(r => r !== R && r.token.toLowerCase() === t.toLowerCase())) return json(res, 400, { error: 'Token sudah dipakai room lain' });
      R.token = t;
    }
    R.name = name;
    R.durationMin = mins;
    if (b.shuffleQuestions !== undefined) R.shuffleQuestions = !!b.shuffleQuestions;
    if (b.shuffleOptions !== undefined) R.shuffleOptions = !!b.shuffleOptions;
    if (b.showScore !== undefined) R.showScore = !!b.showScore;
    if (b.all !== undefined) R.all = !!b.all;
    if (Array.isArray(b.allowed)) {
      R.allowed = [...new Set(b.allowed.map(String))].filter(id => db.participants[id]).slice(0, 5000);
    }
    if (!b.id) db.rooms.push(R);
    save();
    return json(res, 200, { ok: true, room: roomSummary(R) });
  }

  if (p === '/admin/api/room/open' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.id);
    const open = !!b.open;
    let forced = 0;
    if (open) {
      if (!R.questions.length) return json(res, 400, { error: 'Isi soal dulu sebelum membuka room' });
      if (!db.config.proctorHash) return json(res, 400, { error: 'Atur kata sandi pengawas dulu di tab Pengaturan' });
      R.open = true;
    } else {
      R.open = false;
      forced = forceFinishRoom(R);
    }
    save();
    return json(res, 200, { ok: true, open: R.open, forced });
  }

  if (p === '/admin/api/room/delete' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.id);
    db.rooms.splice(db.rooms.indexOf(R), 1);
    for (const x of Object.values(db.participants)) {
      if (x.attempts) delete x.attempts[R.id];
      if (x.roomId === R.id) { x.roomId = ''; if (x.stage === 'exam' || x.stage === 'done') x.stage = 'idle'; }
    }
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/room/duplicate' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.id);
    const C = makeRoom(R.name + ' (salinan)');
    Object.assign(C, {
      durationMin: R.durationMin, shuffleQuestions: R.shuffleQuestions, shuffleOptions: R.shuffleOptions,
      showScore: R.showScore, all: R.all, allowed: R.allowed.slice()
    });
    const map = {};
    C.subtests = R.subtests.map(s => { const n = { ...s, id: rid() }; map[s.id] = n.id; return n; });
    C.questions = R.questions.map(q => JSON.parse(JSON.stringify({ ...q, id: rid(), sub: map[q.sub] || '' })));
    db.rooms.push(C);
    save();
    return json(res, 200, { ok: true, room: roomSummary(C) });
  }

  if (p === '/admin/api/room/regrade' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.id);
    return json(res, 200, { ok: true, regraded: regradeRoom(R) });
  }

  if (p === '/admin/api/room/results' && m === 'GET') {
    return json(res, 200, roomResults(roomOr404(url.searchParams.get('id'))));
  }

  if (p === '/admin/api/room/results.csv' && m === 'GET') {
    const R = roomOr404(url.searchParams.get('id'));
    const rs = roomResults(R);
    const rows = ['id,nama,instansi,kelas,status,nilai,benar,salah,kosong,jumlah_soal,durasi_menit,pelanggaran'];
    for (const r of rs.rows) {
      rows.push([r.id, csvq(r.name), csvq(r.school), csvq(r.kelas), r.status, r.score == null ? '' : r.score,
        r.correct == null ? '' : r.correct, r.wrong == null ? '' : r.wrong, r.blank == null ? '' : r.blank,
        r.count == null ? '' : r.count, r.durationMin == null ? '' : r.durationMin, r.violations].join(','));
    }
    return sendCsv(res, 'hasil-' + safeName(R.name) + '.csv', rows);
  }

  // ---- peserta
  if (p === '/admin/api/participants' && m === 'POST') {
    const b = await readJson(req);
    const list = Array.isArray(b.list) ? b.list.slice(0, 2000) : [];
    const result = [];
    const errors = [];
    for (const it of list) {
      const id = String(it.id || '').trim();
      if (!ID_RE.test(id)) { errors.push(`ID tidak valid: "${clip(id, 30)}"`); continue; }
      let pw = String(it.password || '').trim();
      const existing = db.participants[id];
      if (!pw && !existing) pw = String(crypto.randomInt(100000, 1000000));
      const salt = existing ? existing.salt : crypto.randomBytes(8).toString('hex');
      const rec = existing || { id, stage: 'idle', violations: 0, salt };
      rec.name = clip(it.name || id, 80);
      rec.school = clip(it.school, 80);
      rec.room = clip(it.room, 40);
      if (pw) { rec.salt = salt; rec.passHash = hashPw(pw, salt); }
      db.participants[id] = rec;
      result.push({ id, name: rec.name, password: pw || '(tidak diubah)' });
    }
    save();
    return json(res, 200, { ok: true, saved: result, errors });
  }

  if (p === '/admin/api/reset' && m === 'POST') {
    const b = await readJson(req);
    const part = db.participants[b.id];
    if (!part) return json(res, 404, { error: 'Peserta tidak ditemukan' });
    part.sessionToken = null;
    if (part.stage !== 'done') part.stage = 'idle';
    addEvent(part, 'reset_login', 'oleh admin');
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/reset-attempt' && m === 'POST') {
    const b = await readJson(req);
    const part = db.participants[b.id];
    if (!part) return json(res, 404, { error: 'Peserta tidak ditemukan' });
    const rid_ = String(b.room || part.roomId || '');
    if (part.attempts) delete part.attempts[rid_];
    part.sessionToken = null;
    part.stage = 'idle';
    addEvent(part, 'ulang_ujian', 'jawaban dihapus oleh admin', undefined, rid_);
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/participant/delete' && m === 'POST') {
    const b = await readJson(req);
    if (!db.participants[b.id]) return json(res, 404, { error: 'Peserta tidak ditemukan' });
    delete db.participants[b.id];
    for (const r of db.rooms) r.allowed = r.allowed.filter(x => x !== b.id);
    if (ID_RE.test(String(b.id))) {
      try { fs.rmSync(path.join(PHOTO_DIR, b.id), { recursive: true, force: true }); } catch (e) { /* abaikan */ }
    }
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/detail' && m === 'GET') {
    const id = url.searchParams.get('id') || '';
    const part = db.participants[id];
    if (!part) return json(res, 404, { error: 'Peserta tidak ditemukan' });
    const R = getRoom(url.searchParams.get('room') || part.roomId || '');
    const attempts = db.rooms.filter(r => attemptOf(part, r)).map(r => {
      const a = attemptOf(part, r);
      return { room: r.id, name: r.name, finished: !!a.finished, result: a.finished ? a.result : null };
    });
    return json(res, 200, {
      participant: publicPart(part),
      room: R ? { id: R.id, name: R.name } : null,
      attempts,
      result: R && attemptOf(part, R) && attemptOf(part, R).finished ? attemptOf(part, R).result : null,
      events: db.events.filter(e => e.id === id).slice(-200).reverse(),
      photos: photoList(id).slice(-24).reverse(),
      review: R ? reviewRows(part, R) : []
    });
  }

  if (p.startsWith('/admin/photo/') && m === 'GET') {
    const [, , , id, file] = p.split('/');
    if (!ID_RE.test(id || '') || !/^\d+\.jpg$/.test(file || '')) return json(res, 400, { error: 'Permintaan tidak valid' });
    const fp = path.join(PHOTO_DIR, id, file);
    if (!fs.existsSync(fp)) return json(res, 404, { error: 'Foto tidak ada' });
    res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Cache-Control': 'private, max-age=3600' });
    return fs.createReadStream(fp).pipe(res);
  }

  if (p === '/admin/api/export.csv' && m === 'GET') {
    const rows = ['waktu,id,nama,room,jenis,keterangan'];
    for (const e of db.events) {
      const r = e.room ? getRoom(e.room) : null;
      rows.push([new Date(e.t).toISOString(), e.id, csvq(e.name), csvq(r ? r.name : ''), e.type, csvq(e.detail)].join(','));
    }
    return sendCsv(res, 'log-ujian.csv', rows);
  }

  if (p === '/admin/api/export-nilai.csv' && m === 'GET') {
    const rows = ['room,id,nama,instansi,kelas,status,nilai,benar,salah,kosong,jumlah_soal,pelanggaran'];
    for (const R of db.rooms) {
      for (const r of roomResults(R).rows) {
        rows.push([csvq(R.name), r.id, csvq(r.name), csvq(r.school), csvq(r.kelas), r.status, r.score == null ? '' : r.score,
          r.correct == null ? '' : r.correct, r.wrong == null ? '' : r.wrong, r.blank == null ? '' : r.blank,
          r.count == null ? '' : r.count, r.violations].join(','));
      }
    }
    return sendCsv(res, 'nilai-ujian.csv', rows);
  }

  if (p === '/admin/api/qr' && m === 'GET') {
    const text = url.searchParams.get('text') || '';
    if (!text || text.length > 400) return json(res, 400, { error: 'Teks QR kosong atau terlalu panjang' });
    try { return json(res, 200, qrMatrix(text)); }
    catch (e) { return json(res, 400, { error: 'Teks terlalu panjang untuk QR' }); }
  }

  // ---- bank soal (per room)
  if (p === '/admin/api/questions' && m === 'GET') {
    const R = roomOr404(url.searchParams.get('room'));
    return json(res, 200, { room: { id: R.id, name: R.name, open: R.open }, subtests: R.subtests, questions: R.questions, implicit: !R.subtests.length });
  }

  if (p === '/admin/api/questions/import' && m === 'POST') {
    const b = await readJson(req, 2 * 1024 * 1024);
    const R = roomOr404(b.room);
    const parsed = parseQuestions(b.text);
    if (!parsed.questions.length) return json(res, 400, { error: 'Tidak ada soal valid yang terbaca', errors: parsed.errors });
    const added = applyImport(R, parsed, b.mode === 'replace' ? 'replace' : 'append');
    return json(res, 200, { ok: true, added, errors: parsed.errors, total: R.questions.length });
  }

  if (p === '/admin/api/question' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.room);
    const v = validateQuestion(b);
    let sub = '';
    if (R.subtests.length) {
      const s = R.subtests.find(z => z.id === b.sub);
      if (!s) return json(res, 400, { error: 'Pilih subtes untuk soal ini' });
      sub = s.id;
    }
    if (b.id) {
      const q = R.questions.find(x => x.id === b.id);
      if (!q) return json(res, 404, { error: 'Soal tidak ditemukan' });
      Object.assign(q, v, { sub });
    } else {
      if (R.questions.length >= MAX_QUESTIONS) return json(res, 400, { error: 'Jumlah soal maksimal tercapai' });
      R.questions.push({ id: rid(), sub, ...v });
    }
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/question/delete' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.room);
    const i = R.questions.findIndex(x => x.id === b.id);
    if (i < 0) return json(res, 404, { error: 'Soal tidak ditemukan' });
    R.questions.splice(i, 1);
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/subtest' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.room);
    const name = clip(b.name, 80).trim();
    if (!name) return json(res, 400, { error: 'Nama subtes wajib diisi' });
    const mins = Math.floor(Number(b.durationMin) || 0);
    if (!(mins >= 0 && mins <= 600)) return json(res, 400, { error: 'Durasi 0 sampai 600 menit' });
    if (b.id) {
      const s = R.subtests.find(x => x.id === b.id);
      if (!s) return json(res, 404, { error: 'Subtes tidak ditemukan' });
      s.name = name;
      s.durationMin = mins;
    } else {
      if (R.subtests.some(x => x.name === name)) return json(res, 400, { error: 'Nama subtes sudah ada' });
      R.subtests.push({ id: rid(), name, durationMin: mins });
      ensureGeneral(R);
    }
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/subtest/move' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.room);
    const i = R.subtests.findIndex(x => x.id === b.id);
    const j = b.dir === 'up' ? i - 1 : i + 1;
    if (i < 0 || j < 0 || j >= R.subtests.length) return json(res, 400, { error: 'Tidak bisa dipindah' });
    [R.subtests[i], R.subtests[j]] = [R.subtests[j], R.subtests[i]];
    save();
    return json(res, 200, { ok: true });
  }

  if (p === '/admin/api/subtest/delete' && m === 'POST') {
    const b = await readJson(req);
    const R = roomOr404(b.room);
    const i = R.subtests.findIndex(x => x.id === b.id);
    if (i < 0) return json(res, 404, { error: 'Subtes tidak ditemukan' });
    R.subtests.splice(i, 1);
    R.questions = R.questions.filter(q => q.sub !== b.id);
    save();
    return json(res, 200, { ok: true });
  }

  return json(res, 404, { error: 'Tidak ditemukan' });
}

// ------------------------------------------------------------------ router
function serveHtml(res, file) {
  const html = fs.readFileSync(path.join(__dirname, file));
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(html);
}

const server = http.createServer(async (req, res) => {
  try {
    const p = new URL(req.url, 'http://x').pathname;
    const m = req.method;
    if (m === 'GET' && p === '/') { res.writeHead(302, { Location: '/admin' }); return res.end(); }
    if (m === 'GET' && p === '/admin') return serveHtml(res, 'admin.html');
    if (m === 'GET' && p === '/exam') return serveHtml(res, 'exam.html');
    if (p === '/api/ping') return json(res, 200, { ok: true });
    if (p.startsWith('/api/')) return await participantApi(req, res, p, m);
    if (p.startsWith('/admin/')) return await adminApi(req, res, p, m);
    return json(res, 404, { error: 'Tidak ditemukan' });
  } catch (e) {
    if (e.status) return json(res, e.status, { error: e.message });
    console.error(e);
    return json(res, 500, { error: 'Kesalahan server' });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`Server ujian jalan di port ${PORT}`);
  console.log(`Dashboard admin: http://localhost:${PORT}/admin`);
  const ips = lanIps();
  if (ips.length) console.log('Alamat untuk HP peserta: ' + ips.map(i => `http://${i}:${PORT}`).join('  '));
  if (ADMIN_PASSWORD === 'admin123') console.log('PERINGATAN: ganti kata sandi admin dengan ADMIN_PASSWORD=...');
});
