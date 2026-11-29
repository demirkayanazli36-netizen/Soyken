'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  WATCH_PARTY_RTDB_URL,
  WATCH_PARTY_CONFIG,
  generateRoomCode,
  normalizeRoomCode,
  isValidRoomCode,
  clampPlaybackSpeed,
  sanitizeContentPayload,
  sanitizeChatMessage,
  evaluateRateLimitWindow,
  createWatchPartyHandlers,
} = require('./watchParty');

test('WATCH_PARTY_RTDB_URL points to the verified gen-lang-client-0649889808 instance', () => {
  assert.equal(
    WATCH_PARTY_RTDB_URL,
    'https://gen-lang-client-0649889808-default-rtdb.firebaseio.com',
  );
});

test('generateRoomCode produces valid 6-char unambiguous uppercase codes', () => {
  for (let i = 0; i < 50; i += 1) {
    const code = generateRoomCode();
    assert.equal(code.length, WATCH_PARTY_CONFIG.ROOM_CODE_LENGTH);
    assert.equal(isValidRoomCode(code), true);
    for (const ch of code) {
      assert.equal(WATCH_PARTY_CONFIG.ROOM_CODE_ALPHABET.includes(ch), true);
    }
  }
  assert.equal(normalizeRoomCode(' ab2-3cd '), 'AB23CD');
  assert.equal(isValidRoomCode('AB23CD'), true);
  assert.equal(isValidRoomCode('AB23'), false);
  assert.equal(isValidRoomCode('AB23$!'), false);
});

test('sanitizeContentPayload strips unknown fields and blocks stream URLs in metadata', () => {
  const clean = sanitizeContentPayload({
    contentId: 'wp_live_tv_abc123',
    contentType: 'LIVE_TV',
    contentTitle: 'TRT 1 HD',
    normalizedTitle: 'trt 1',
    tvgId: 'trt1.tr',
    categoryHint: 'Ulusal',
    // Attempt to smuggle private streamUrl & credentials
    streamUrl: 'http://secret.iptv.example/live/user/pass/1.ts',
    password: 'secret',
  });

  assert.equal(clean.ok, true);
  assert.equal('streamUrl' in clean.content, false);
  assert.equal('password' in clean.content, false);
  assert.equal(clean.content.contentId, 'wp_live_tv_abc123');
  assert.equal(clean.content.contentType, 'LIVE_TV');

  // Direct URL smuggled inside title MUST be rejected
  const smuggled = sanitizeContentPayload({
    contentId: 'wp_live_tv_abc123',
    contentType: 'LIVE_TV',
    contentTitle: 'https://secret.iptv.example/live.m3u8',
  });
  assert.equal(smuggled.ok, false);
  assert.equal(smuggled.error, 'FORBIDDEN_STREAM_URL');
});

test('sanitizeChatMessage cleans control characters and enforces 300-char limit', () => {
  const valid = sanitizeChatMessage('  Harika gol!\u0007\n\n\n\nSüper  ');
  assert.equal(valid.ok, true);
  assert.equal(valid.text, 'Harika gol!\n\nSüper');

  assert.equal(sanitizeChatMessage('   ').ok, false);
  assert.equal(sanitizeChatMessage('x'.repeat(301)).ok, false);
});

test('clampPlaybackSpeed bounds speed safely to [0.5, 2.0]', () => {
  assert.equal(clampPlaybackSpeed(1.0), 1.0);
  assert.equal(clampPlaybackSpeed(0.1), 0.5);
  assert.equal(clampPlaybackSpeed(5.0), 2.0);
  assert.equal(clampPlaybackSpeed(Number.NaN), 1.0);
});

test('evaluateRateLimitWindow enforces min interval, burst limit, and brute-force lockout', () => {
  const t0 = 1_000_000;
  let state = null;

  // 5 allowed failed attempts
  for (let i = 0; i < 5; i += 1) {
    const res = evaluateRateLimitWindow({
      existing: state,
      nowMs: t0 + i * 1000,
      windowMs: 5 * 60 * 1000,
      maxRequests: 5,
      lockoutMs: 60 * 1000,
    });
    assert.equal(res.allowed, true);
    state = res.nextState;
  }

  // 6th attempt triggers lockout
  const blocked = evaluateRateLimitWindow({
    existing: state,
    nowMs: t0 + 6000,
    windowMs: 5 * 60 * 1000,
    maxRequests: 5,
    lockoutMs: 60 * 1000,
  });
  assert.equal(blocked.allowed, false);
  assert.equal(blocked.locked, true);
  assert.equal(blocked.retryAfterMs, 60 * 1000);

  // Subsequent attempt during lockout stays locked
  const stillLocked = evaluateRateLimitWindow({
    existing: blocked.nextState,
    nowMs: t0 + 26000,
    windowMs: 5 * 60 * 1000,
    maxRequests: 5,
    lockoutMs: 60 * 1000,
  });
  assert.equal(stillLocked.allowed, false);
  assert.equal(stillLocked.locked, true);
  assert.equal(stillLocked.retryAfterMs, 40 * 1000);

  // Chat minIntervalMs enforcement
  const msg1 = evaluateRateLimitWindow({
    existing: null,
    nowMs: t0,
    windowMs: 60_000,
    maxRequests: 20,
    minIntervalMs: 1200,
  });
  assert.equal(msg1.allowed, true);

  const msgTooFast = evaluateRateLimitWindow({
    existing: msg1.nextState,
    nowMs: t0 + 400,
    windowMs: 60_000,
    maxRequests: 20,
    minIntervalMs: 1200,
  });
  assert.equal(msgTooFast.allowed, false);
  assert.equal(msgTooFast.retryAfterMs, 800);
});

test('functions/index.js preserves existing billing exports AND exports all 6 Watch Party functions', () => {
  const fs = require('node:fs');
  const path = require('node:path');
  const indexSource = fs.readFileSync(path.join(__dirname, 'index.js'), 'utf8');

  // Verify existing billing functions remain defined & exported untouched
  assert.match(indexSource, /exports\.verifyPlaySubscription\s*=\s*onRequest\(/);
  assert.match(indexSource, /exports\.playRtdnWebhook\s*=\s*onMessagePublished\(/);
  assert.match(
    indexSource,
    /ai-studio-android-soykenpl-53c6cd02-d945-4e02-aa9f-5926a37a6c5f/,
  );

  // Verify all 6 Watch Party Cloud Functions are wired and exported from index.js
  for (const fnName of [
    'createWatchPartyRoom',
    'joinWatchPartyRoom',
    'leaveWatchPartyRoom',
    'closeWatchPartyRoom',
    'sendPlaybackCommand',
    'sendWatchPartyMessage',
  ]) {
    assert.match(indexSource, new RegExp(`exports\\.${fnName}\\s*=\\s*watchPartyEndpoints\\.${fnName}`));
  }
});

// ---------------------------------------------------------------------------
// In-memory mock harness for HTTP Cloud Functions handlers
// ---------------------------------------------------------------------------

function createMockFirestore() {
  const docs = new Map();
  let autoIdSeq = 0;
  let writeCount = 0;
  let failNextTransactionOnWrite = false;
  let failTransactionPredicate = null;

  function makeSnap(path) {
    const exists = docs.has(path);
    const data = exists ? structuredClone(docs.get(path)) : undefined;
    return {
      exists,
      id: path.split('/').pop(),
      data: () => (exists ? structuredClone(data) : undefined),
    };
  }

  function makeDocRef(path) {
    return {
      path,
      id: path.split('/').pop(),
      collection(subName) {
        return makeCollectionRef(`${path}/${subName}`);
      },
      async get() {
        return makeSnap(path);
      },
      async set(data, opts) {
        writeCount += 1;
        if (opts?.merge && docs.has(path)) {
          docs.set(path, { ...docs.get(path), ...structuredClone(data) });
        } else {
          docs.set(path, structuredClone(data));
        }
      },
      async update(data) {
        writeCount += 1;
        if (!docs.has(path)) {
          throw new Error(`NOT_FOUND: ${path}`);
        }
        docs.set(path, { ...docs.get(path), ...structuredClone(data) });
      },
      async delete() {
        writeCount += 1;
        docs.delete(path);
      },
    };
  }

  function makeCollectionRef(colPath) {
    return {
      doc(docId) {
        const id = docId || `auto_doc_${++autoIdSeq}`;
        return makeDocRef(`${colPath}/${id}`);
      },
    };
  }

  const db = {
    collection(name) {
      return makeCollectionRef(name);
    },
    async runTransaction(fn) {
      if (typeof failTransactionPredicate === 'function' && failTransactionPredicate()) {
        throw new Error('SIMULATED_FIRESTORE_TX_FAILURE');
      }
      const ops = [];
      const tx = {
        async get(ref) {
          return makeSnap(ref.path);
        },
        set(ref, data, opts) {
          ops.push({ type: 'set', ref, data: structuredClone(data), opts });
        },
        update(ref, data) {
          ops.push({ type: 'update', ref, data: structuredClone(data) });
        },
        delete(ref) {
          ops.push({ type: 'delete', ref });
        },
      };
      const result = await fn(tx);
      if (failNextTransactionOnWrite && ops.length > 0) {
        failNextTransactionOnWrite = false;
        throw new Error('SIMULATED_ROLLBACK_FAILURE');
      }
      for (const op of ops) {
        writeCount += 1;
        if (op.type === 'set') {
          if (op.opts?.merge && docs.has(op.ref.path)) {
            docs.set(op.ref.path, { ...docs.get(op.ref.path), ...op.data });
          } else {
            docs.set(op.ref.path, op.data);
          }
        } else if (op.type === 'update') {
          if (!docs.has(op.ref.path)) {
            throw new Error(`NOT_FOUND: ${op.ref.path}`);
          }
          docs.set(op.ref.path, { ...docs.get(op.ref.path), ...op.data });
        } else if (op.type === 'delete') {
          docs.delete(op.ref.path);
        }
      }
      return result;
    },
  };

  return {
    db,
    docs,
    getWriteCount: () => writeCount,
    resetWriteCount: () => {
      writeCount = 0;
    },
    seed(path, data) {
      docs.set(path, structuredClone(data));
    },
    failTransactionWhen(predicate) {
      failTransactionPredicate = predicate;
    },
  };
}

function createMockRtdb({ failOnSet = false } = {}) {
  const tree = {};
  let pushSeq = 0;
  let mutationCount = 0;

  function splitPath(path) {
    return path.split('/').filter(Boolean);
  }

  function getAt(path) {
    const parts = splitPath(path);
    let cur = tree;
    for (const p of parts) {
      if (cur == null || typeof cur !== 'object' || !(p in cur)) return undefined;
      cur = cur[p];
    }
    return cur;
  }

  function setAt(path, value) {
    const parts = splitPath(path);
    if (parts.length === 0) return;
    let cur = tree;
    for (let i = 0; i < parts.length - 1; i += 1) {
      const key = parts[i];
      if (!cur[key] || typeof cur[key] !== 'object') {
        cur[key] = {};
      }
      cur = cur[key];
    }
    const leaf = parts[parts.length - 1];
    if (value === null || value === undefined) {
      delete cur[leaf];
    } else {
      cur[leaf] = structuredClone(value);
    }
  }

  function makeRef(path) {
    return {
      path,
      key: splitPath(path).pop() || null,
      child(sub) {
        return makeRef(`${path}/${sub}`);
      },
      push(val) {
        const key = `evt_${++pushSeq}`;
        const childRef = makeRef(`${path}/${key}`);
        if (val !== undefined) {
          mutationCount += 1;
          setAt(childRef.path, val);
          return Promise.resolve(childRef);
        }
        return childRef;
      },
      async set(val) {
        if (failOnSet) {
          throw new Error('SIMULATED_RTDB_WRITE_FAILURE');
        }
        mutationCount += 1;
        setAt(path, val);
      },
      async update(patch) {
        mutationCount += 1;
        for (const [relPath, val] of Object.entries(patch)) {
          setAt(`${path}/${relPath}`, val);
        }
      },
      async remove() {
        mutationCount += 1;
        setAt(path, null);
      },
      async transaction(updater) {
        mutationCount += 1;
        const current = getAt(path);
        const next = updater(current === undefined ? null : structuredClone(current));
        setAt(path, next);
        return {
          committed: true,
          snapshot: { val: () => structuredClone(next) },
        };
      },
      orderByChild() {
        return {
          once: async () => ({
            numChildren: () => 0,
            forEach: () => {},
          }),
        };
      },
    };
  }

  return {
    rtdb: {
      ref(rootPath) {
        return makeRef(rootPath);
      },
    },
    tree,
    getAt,
    setAt,
    getMutationCount: () => mutationCount,
    resetMutationCount: () => {
      mutationCount = 0;
    },
  };
}

function createMockAdmin(tokenToUser) {
  return {
    appCheck: () => ({
      verifyToken: async () => ({ appId: 'test-app' }),
    }),
    auth: () => ({
      verifyIdToken: async (token) => {
        const user = tokenToUser[token];
        if (!user) throw new Error('auth/invalid-id-token');
        return user;
      },
    }),
  };
}

function createMockReqRes({ method = 'POST', token = 'host-token', body = {} }) {
  const req = {
    method,
    body,
    get(header) {
      if (header.toLowerCase() === 'authorization') {
        return token ? `Bearer ${token}` : '';
      }
      return '';
    },
  };
  const res = {
    statusCode: 200,
    payload: null,
    status(code) {
      this.statusCode = code;
      return this;
    },
    json(data) {
      this.payload = data;
      return this;
    },
  };
  return { req, res };
}

function createMockLogger() {
  const logs = { info: [], warn: [], error: [] };
  return {
    logs,
    logger: {
      info: (msg, meta) => logs.info.push({ msg, meta }),
      warn: (msg, meta) => logs.warn.push({ msg, meta }),
      error: (msg, meta) => logs.error.push({ msg, meta }),
    },
  };
}

const MOCK_FIELD_VALUE = {
  serverTimestamp: () => '__SERVER_TIMESTAMP__',
};

test('leaveWatchPartyRoom rejects non-member with 403 NOT_ROOM_MEMBER and performs ZERO Firestore or RTDB writes', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_alpha', {
    roomCode: 'AB23CD',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_rooms/room_alpha/participants/host_uid', {
    role: 'HOST',
    displayName: 'Host',
  });
  fsMock.seed('watch_party_rooms/room_alpha/participants/member_uid', {
    role: 'MEMBER',
    displayName: 'Member',
  });
  fsMock.seed('watch_party_room_codes/AB23CD', {
    roomId: 'room_alpha',
    hostId: 'host_uid',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_alpha', {
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 1 },
  });
  fsMock.resetWriteCount();
  rtdbMock.resetMutationCount();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'outsider-token': {
        uid: 'outsider_uid',
        name: 'Outsider',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'outsider-token',
    body: { roomId: 'room_alpha' },
  });
  await handlers.leaveWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 403);
  assert.equal(res.payload.error, 'NOT_ROOM_MEMBER');
  assert.equal(fsMock.getWriteCount(), 0);
  assert.equal(rtdbMock.getMutationCount(), 0);

  // Room & participantCount remain completely untouched
  assert.equal(fsMock.docs.get('watch_party_rooms/room_alpha').status, 'ACTIVE');
  assert.equal(fsMock.docs.get('watch_party_rooms/room_alpha').participantCount, 2);
  assert.equal(fsMock.docs.has('watch_party_room_codes/AB23CD'), true);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_alpha/members/host_uid'), true);
});

test('leaveWatchPartyRoom decrements participantCount for regular member and cleans only their RTDB nodes', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_beta', {
    roomCode: 'CD45EF',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_rooms/room_beta/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_rooms/room_beta/participants/member_uid', { role: 'MEMBER' });
  fsMock.seed('watch_party_room_codes/CD45EF', { roomId: 'room_beta', active: true });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_beta', {
    members: { host_uid: true, member_uid: true },
    presence: {
      host_uid: { online: true },
      member_uid: { online: true },
    },
    connectionStatus: {
      host_uid: { state: 'ONLINE' },
      member_uid: { state: 'ONLINE' },
    },
    playbackState: { commandSequence: 2 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'member-token': {
        uid: 'member_uid',
        name: 'Guest',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'member-token',
    body: { roomId: 'room_beta' },
  });
  await handlers.leaveWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 200);
  assert.deepEqual(res.payload, { ok: true, roomClosed: false });
  assert.equal(fsMock.docs.get('watch_party_rooms/room_beta').status, 'ACTIVE');
  assert.equal(fsMock.docs.get('watch_party_rooms/room_beta').participantCount, 1);
  assert.equal(fsMock.docs.has('watch_party_rooms/room_beta/participants/member_uid'), false);
  assert.equal(fsMock.docs.has('watch_party_room_codes/CD45EF'), true);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_beta/members/member_uid'), undefined);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_beta/presence/member_uid'), undefined);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_beta/connectionStatus/member_uid'), undefined);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_beta/members/host_uid'), true);
});

test('leaveWatchPartyRoom by host closes room, deletes room code, and removes RTDB room node', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_gamma', {
    roomCode: 'GH67JK',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_rooms/room_gamma/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_rooms/room_gamma/participants/member_uid', { role: 'MEMBER' });
  fsMock.seed('watch_party_room_codes/GH67JK', { roomId: 'room_gamma', active: true });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_gamma', {
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 4 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': {
        uid: 'host_uid',
        name: 'Host',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_gamma' },
  });
  await handlers.leaveWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 200);
  assert.deepEqual(res.payload, { ok: true, roomClosed: true });
  assert.equal(fsMock.docs.get('watch_party_rooms/room_gamma').status, 'CLOSED');
  assert.equal(fsMock.docs.get('watch_party_rooms/room_gamma').participantCount, 1);
  assert.equal(fsMock.docs.has('watch_party_rooms/room_gamma/participants/host_uid'), false);
  assert.equal(fsMock.docs.has('watch_party_room_codes/GH67JK'), false);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_gamma'), undefined);
});

test('createWatchPartyRoom rolls back Firestore room, participant, and room code when RTDB write fails', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnSet: true });
  const { logger, logs } = createMockLogger();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': {
        uid: 'host_uid',
        name: 'Host User',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: {
      contentId: 'wp_vod_movie1',
      contentType: 'VOD',
      contentTitle: 'Test Movie',
      playbackPosition: 12000,
      isPlaying: true,
    },
  });
  await handlers.createWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 500);
  assert.equal(res.payload.error, 'CREATE_ROOM_FAILED');

  // Verify Firestore rollback closed the room, deleted host participant, and removed room code
  const roomEntries = [...fsMock.docs.entries()].filter(([k]) =>
    /^watch_party_rooms\/[^/]+$/.test(k),
  );
  assert.equal(roomEntries.length, 1);
  const [roomPath, roomDoc] = roomEntries[0];
  assert.equal(roomDoc.status, 'CLOSED');
  assert.equal(roomDoc.participantCount, 0);
  assert.equal(fsMock.docs.has(`${roomPath}/participants/host_uid`), false);
  assert.equal(fsMock.docs.has(`watch_party_room_codes/${roomDoc.roomCode}`), false);

  // Verify RTDB init failure was logged
  assert.equal(
    logs.error.some((entry) => entry.msg.includes('RTDB init failed; rolling back Firestore room')),
    true,
  );
});

test('createWatchPartyRoom logs rollback error if Firestore rollback itself throws after RTDB failure', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnSet: true });
  const { logger, logs } = createMockLogger();

  // Fail the 3rd transaction (1st = rate limit, 2nd = room creation, 3rd = rollback)
  let txCount = 0;
  fsMock.failTransactionWhen(() => {
    txCount += 1;
    return txCount === 3;
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': {
        uid: 'host_uid',
        name: 'Host User',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: {
      contentId: 'wp_live_tv_ch1',
      contentType: 'LIVE_TV',
      contentTitle: 'TRT 1',
      isPlaying: true,
    },
  });
  await handlers.createWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 500);
  assert.equal(res.payload.error, 'CREATE_ROOM_FAILED');
  assert.equal(
    logs.error.some((entry) => entry.msg.includes('createWatchPartyRoom Firestore rollback failed')),
    true,
  );
});

test('createWatchPartyRoom normal success creates ACTIVE Firestore room, code, and RTDB initial state', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnSet: false });
  const { logger } = createMockLogger();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': {
        uid: 'host_uid',
        name: 'Host User',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: {
      contentId: 'wp_vod_99',
      contentType: 'VOD',
      contentTitle: 'Inception',
      playbackPosition: 45000,
      isPlaying: true,
      playbackSpeed: 1.0,
    },
  });
  await handlers.createWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 200);
  const { roomId, roomCode, hostId, commandSequence } = res.payload;
  assert.equal(hostId, 'host_uid');
  assert.equal(commandSequence, 1);
  assert.equal(isValidRoomCode(roomCode), true);

  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'ACTIVE');
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).participantCount, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}/participants/host_uid`).role, 'HOST');
  assert.equal(fsMock.docs.get(`watch_party_room_codes/${roomCode}`).roomId, roomId);
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/members/host_uid`), true);
  assert.equal(
    rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/playbackState/commandSequence`),
    1,
  );
  assert.equal(
    rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/playbackState/playbackPosition`),
    45000,
  );
});

