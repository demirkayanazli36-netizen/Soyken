'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  WATCH_PARTY_RTDB_URL,
  WATCH_PARTY_CONFIG,
  ALLOWED_ACTIONS,
  generateRoomCode,
  normalizeRoomCode,
  isValidRoomCode,
  clampPlaybackSpeed,
  evaluatePremiumEntitlement,
  pruneSyncEventsMap,
  sanitizeContentPayload,
  sanitizeChatMessage,
  evaluateRateLimitWindow,
  createWatchPartyHandlers,
} = require('./watchParty');

const NOW_MS = 1_750_000_000_000;
const FUTURE_EXPIRY_MS = NOW_MS + 30 * 24 * 60 * 60 * 1000;

function makeActivePremiumDoc(overrides = {}) {
  return {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    productId: 'soyken_premium',
    basePlanId: 'monthly',
    expiryTimeMillis: FUTURE_EXPIRY_MS,
    autoRenewing: true,
    ...overrides,
  };
}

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

test('evaluatePremiumEntitlement enforces productId, monthly/yearly basePlanId, state, and expiry', () => {
  assert.equal(evaluatePremiumEntitlement(makeActivePremiumDoc(), NOW_MS).entitled, true);
  assert.equal(
    evaluatePremiumEntitlement(
      makeActivePremiumDoc({
        basePlanId: 'yearly',
        subscriptionState: 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD',
      }),
      NOW_MS,
    ).entitled,
    true,
  );
  assert.equal(
    evaluatePremiumEntitlement(
      makeActivePremiumDoc({
        subscriptionState: 'SUBSCRIPTION_STATE_CANCELED',
        expiryTimeMillis: NOW_MS + 60_000,
      }),
      NOW_MS,
    ).entitled,
    true,
  );

  // Denied cases
  assert.equal(evaluatePremiumEntitlement(null, NOW_MS).reason, 'ENTITLEMENT_MISSING');
  assert.equal(
    evaluatePremiumEntitlement(makeActivePremiumDoc({ active: false }), NOW_MS).reason,
    'ENTITLEMENT_INACTIVE',
  );
  assert.equal(
    evaluatePremiumEntitlement(makeActivePremiumDoc({ expiryTimeMillis: NOW_MS - 1 }), NOW_MS)
      .reason,
    'ENTITLEMENT_EXPIRED',
  );
  assert.equal(
    evaluatePremiumEntitlement(makeActivePremiumDoc({ productId: 'other_sku' }), NOW_MS).reason,
    'PRODUCT_MISMATCH',
  );
  assert.equal(
    evaluatePremiumEntitlement(makeActivePremiumDoc({ basePlanId: 'weekly' }), NOW_MS).reason,
    'INVALID_BASE_PLAN',
  );
  assert.equal(
    evaluatePremiumEntitlement(
      makeActivePremiumDoc({ subscriptionState: 'SUBSCRIPTION_STATE_ON_HOLD' }),
      NOW_MS,
    ).reason,
    'STATE_NOT_ENTITLED',
  );
});

test('ALLOWED_ACTIONS excludes LEAVE_ROOM and permits only valid playback commands', () => {
  assert.equal(ALLOWED_ACTIONS.has('LEAVE_ROOM'), false);
  for (const action of ['PLAY', 'PAUSE', 'SEEK', 'RESUME', 'CONTENT_CHANGE']) {
    assert.equal(ALLOWED_ACTIONS.has(action), true);
  }
});

test('pruneSyncEventsMap retains strictly the newest maxRetained events by commandSequence', () => {
  const input = {};
  for (let i = 1; i <= 65; i += 1) {
    input[`evt_${String(i).padStart(3, '0')}`] = { commandSequence: i };
  }
  const pruned = pruneSyncEventsMap(input, 50);
  const seqs = Object.values(pruned)
    .map((e) => e.commandSequence)
    .sort((a, b) => a - b);
  assert.equal(seqs.length, 50);
  assert.equal(seqs[0], 16);
  assert.equal(seqs[seqs.length - 1], 65);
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
    assert.match(
      indexSource,
      new RegExp(`exports\\.${fnName}\\s*=\\s*watchPartyEndpoints\\.${fnName}`),
    );
  }
});

// ---------------------------------------------------------------------------
// In-memory mock harness for HTTP Cloud Functions handlers
// ---------------------------------------------------------------------------

function createMockFirestore() {
  const docs = new Map();
  let autoIdSeq = 0;
  let writeCount = 0;
  let failTransactionPredicate = null;
  let failGetPathPredicate = null;
  let txQueue = Promise.resolve();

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
        if (typeof failGetPathPredicate === 'function' && failGetPathPredicate(path)) {
          throw new Error(`SIMULATED_FIRESTORE_GET_ERROR:${path}`);
        }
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
    runTransaction(fn) {
      // Serialize concurrent transactions just like Firestore's optimistic concurrency retry loop
      const run = txQueue.then(async () => {
        if (typeof failTransactionPredicate === 'function' && failTransactionPredicate()) {
          throw new Error('SIMULATED_FIRESTORE_TX_FAILURE');
        }
        const ops = [];
        const tx = {
          async get(ref) {
            if (typeof failGetPathPredicate === 'function' && failGetPathPredicate(ref.path)) {
              throw new Error(`SIMULATED_FIRESTORE_GET_ERROR:${ref.path}`);
            }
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
      });
      txQueue = run.catch(() => {});
      return run;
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
    failGetWhen(predicate) {
      failGetPathPredicate = predicate;
    },
  };
}

function createMockRtdb({
  failOnSet = false,
  failOnTransaction = false,
  failOnUpdate = false,
  failOnRemove = false,
  onBeforeTransaction = null,
} = {}) {
  const tree = {};
  let pushSeq = 0;
  let mutationCount = 0;
  const flags = { failOnSet, failOnTransaction, failOnUpdate, failOnRemove };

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
        if (flags.failOnSet) {
          throw new Error('SIMULATED_RTDB_WRITE_FAILURE');
        }
        mutationCount += 1;
        setAt(path, val);
      },
      async update(patch) {
        if (flags.failOnUpdate) {
          throw new Error('SIMULATED_RTDB_UPDATE_FAILURE');
        }
        mutationCount += 1;
        for (const [relPath, val] of Object.entries(patch)) {
          setAt(`${path}/${relPath}`, val);
        }
      },
      async remove() {
        if (flags.failOnRemove) {
          throw new Error('SIMULATED_RTDB_REMOVE_FAILURE');
        }
        mutationCount += 1;
        setAt(path, null);
      },
      async transaction(updater) {
        if (typeof onBeforeTransaction === 'function') {
          await onBeforeTransaction(path);
        }
        if (flags.failOnTransaction) {
          throw new Error('SIMULATED_RTDB_TX_FAILURE');
        }
        const current = getAt(path);
        const next = updater(current === undefined ? null : structuredClone(current));
        if (next === undefined) {
          // Firebase RTDB abort semantics: committed = false and tree unchanged
          return {
            committed: false,
            snapshot: { val: () => (current === undefined ? null : structuredClone(current)) },
          };
        }
        mutationCount += 1;
        setAt(path, next);
        return {
          committed: true,
          snapshot: { val: () => structuredClone(next) },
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
    flags,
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

// ---------------------------------------------------------------------------
// Existing Regression Tests (Preserved + aligned with Premium host model)
// ---------------------------------------------------------------------------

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
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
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
    clockMs: () => NOW_MS,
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
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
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
    clockMs: () => NOW_MS,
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
  assert.equal(
    rtdbMock.getAt('watch_party_rtdb/rooms/room_beta/connectionStatus/member_uid'),
    undefined,
  );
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
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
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
    clockMs: () => NOW_MS,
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

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());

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
    clockMs: () => NOW_MS,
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

  const roomEntries = [...fsMock.docs.entries()].filter(([k]) =>
    /^watch_party_rooms\/[^/]+$/.test(k),
  );
  assert.equal(roomEntries.length, 1);
  const [roomPath, roomDoc] = roomEntries[0];
  assert.equal(roomDoc.status, 'CLOSED');
  assert.equal(roomDoc.participantCount, 0);
  assert.equal(fsMock.docs.has(`${roomPath}/participants/host_uid`), false);
  assert.equal(fsMock.docs.has(`watch_party_room_codes/${roomDoc.roomCode}`), false);

  assert.equal(
    logs.error.some((entry) => entry.msg.includes('RTDB init failed; rolling back Firestore room')),
    true,
  );
});

test('createWatchPartyRoom logs rollback error if Firestore rollback itself throws after RTDB failure', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnSet: true });
  const { logger, logs } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());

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
    clockMs: () => NOW_MS,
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

test('createWatchPartyRoom normal success for active Premium host creates ACTIVE Firestore room, code, and RTDB initial state', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnSet: false });
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc({ basePlanId: 'yearly' }));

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
    clockMs: () => NOW_MS,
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
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).lastCommandSequence, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}/participants/host_uid`).role, 'HOST');
  assert.equal(fsMock.docs.get(`watch_party_room_codes/${roomCode}`).roomId, roomId);
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/meta/status`), 'ACTIVE');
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

// ---------------------------------------------------------------------------
// Production Hardening Tests: Premium Authorization, Concurrency & Consistency
// ---------------------------------------------------------------------------

test('createWatchPartyRoom denies free user and expired Premium user with 403 PREMIUM_REQUIRED and zero mutations', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed(
    'users/expired_uid/entitlements/premium',
    makeActivePremiumDoc({ expiryTimeMillis: NOW_MS - 10_000 }),
  );
  fsMock.resetWriteCount();
  rtdbMock.resetMutationCount();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'free-token': {
        uid: 'free_uid',
        name: 'Free User',
        firebase: { sign_in_provider: 'google.com' },
      },
      'expired-token': {
        uid: 'expired_uid',
        name: 'Expired Pro',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const freeCall = createMockReqRes({
    token: 'free-token',
    body: { contentId: 'wp_live_1', contentType: 'LIVE_TV', contentTitle: 'TRT 1' },
  });
  await handlers.createWatchPartyRoom(freeCall.req, freeCall.res);
  assert.equal(freeCall.res.statusCode, 403);
  assert.equal(freeCall.res.payload.error, 'PREMIUM_REQUIRED');

  const expiredCall = createMockReqRes({
    token: 'expired-token',
    body: { contentId: 'wp_live_1', contentType: 'LIVE_TV', contentTitle: 'TRT 1' },
  });
  await handlers.createWatchPartyRoom(expiredCall.req, expiredCall.res);
  assert.equal(expiredCall.res.statusCode, 403);
  assert.equal(expiredCall.res.payload.error, 'PREMIUM_REQUIRED');
  assert.equal(expiredCall.res.payload.reason, 'ENTITLEMENT_EXPIRED');

  assert.equal(fsMock.getWriteCount(), 0);
  assert.equal(rtdbMock.getMutationCount(), 0);
});

test('createWatchPartyRoom returns 503 ENTITLEMENT_CHECK_FAILED (never PREMIUM_REQUIRED) on Firestore entitlement read error', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.failGetWhen((p) => p === 'users/host_uid/entitlements/premium');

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
    clockMs: () => NOW_MS,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: { contentId: 'wp_live_1', contentType: 'LIVE_TV', contentTitle: 'TRT 1' },
  });
  await handlers.createWatchPartyRoom(req, res);

  assert.equal(res.statusCode, 503);
  assert.equal(res.payload.error, 'ENTITLEMENT_CHECK_FAILED');
  assert.notEqual(res.payload.error, 'PREMIUM_REQUIRED');
});

test('anonymous user is rejected with 401 UNAUTHENTICATED across all Watch Party endpoints', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'anon-token': {
        uid: 'anon_uid',
        firebase: { sign_in_provider: 'anonymous' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  for (const [fnName, body] of [
    ['createWatchPartyRoom', { contentId: 'c1', contentTitle: 'X' }],
    ['joinWatchPartyRoom', { roomCode: 'AB23CD' }],
    ['leaveWatchPartyRoom', { roomId: 'room1' }],
    ['closeWatchPartyRoom', { roomId: 'room1' }],
    ['sendPlaybackCommand', { roomId: 'room1', action: 'PLAY' }],
    ['sendWatchPartyMessage', { roomId: 'room1', text: 'Hi' }],
  ]) {
    const { req, res } = createMockReqRes({ token: 'anon-token', body });
    await handlers[fnName](req, res);
    assert.equal(res.statusCode, 401, `${fnName} must reject anonymous`);
    assert.equal(res.payload.error, 'UNAUTHENTICATED');
  }
});

test('free user can join room, chat, and leave; Premium non-host cannot control playback or close room', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  fsMock.seed('users/premium_guest/entitlements/premium', makeActivePremiumDoc());
  // free_guest has NO entitlement document

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': {
        uid: 'host_uid',
        name: 'Host',
        firebase: { sign_in_provider: 'google.com' },
      },
      'free-token': {
        uid: 'free_guest',
        name: 'Free Guest',
        firebase: { sign_in_provider: 'google.com' },
      },
      'pro-guest-token': {
        uid: 'premium_guest',
        name: 'Pro Guest',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // 1. Host creates room
  const createCall = createMockReqRes({
    token: 'host-token',
    body: { contentId: 'wp_vod_1', contentType: 'VOD', contentTitle: 'Dune', isPlaying: true },
  });
  await handlers.createWatchPartyRoom(createCall.req, createCall.res);
  assert.equal(createCall.res.statusCode, 200);
  const { roomId, roomCode } = createCall.res.payload;

  // 2. Free user joins room
  const joinFree = createMockReqRes({ token: 'free-token', body: { roomCode } });
  await handlers.joinWatchPartyRoom(joinFree.req, joinFree.res);
  assert.equal(joinFree.res.statusCode, 200);
  assert.equal(joinFree.res.payload.role, 'MEMBER');
  assert.equal(joinFree.res.payload.participantCount, 2);

  // 3. Premium guest joins room
  const joinPro = createMockReqRes({ token: 'pro-guest-token', body: { roomCode } });
  await handlers.joinWatchPartyRoom(joinPro.req, joinPro.res);
  assert.equal(joinPro.res.statusCode, 200);
  assert.equal(joinPro.res.payload.participantCount, 3);

  // 4. Free user sends chat message
  const chatFree = createMockReqRes({
    token: 'free-token',
    body: { roomId, text: 'Harika sahne!' },
  });
  await handlers.sendWatchPartyMessage(chatFree.req, chatFree.res);
  assert.equal(chatFree.res.statusCode, 200);
  assert.ok(chatFree.res.payload.messageId);

  // 5. Premium non-host CANNOT send playback command or close room
  const proCmd = createMockReqRes({
    token: 'pro-guest-token',
    body: { roomId, action: 'PAUSE', playbackPosition: 5000, isPlaying: false },
  });
  await handlers.sendPlaybackCommand(proCmd.req, proCmd.res);
  assert.equal(proCmd.res.statusCode, 403);
  assert.equal(proCmd.res.payload.error, 'FORBIDDEN_HOST_ONLY');

  const proClose = createMockReqRes({
    token: 'pro-guest-token',
    body: { roomId },
  });
  await handlers.closeWatchPartyRoom(proClose.req, proClose.res);
  assert.equal(proClose.res.statusCode, 403);
  assert.equal(proClose.res.payload.error, 'FORBIDDEN_HOST_ONLY');

  // 6. Free user leaves room cleanly
  const leaveFree = createMockReqRes({ token: 'free-token', body: { roomId } });
  await handlers.leaveWatchPartyRoom(leaveFree.req, leaveFree.res);
  assert.equal(leaveFree.res.statusCode, 200);
  assert.equal(leaveFree.res.payload.roomClosed, false);
});

test('host who loses Premium cannot send playback commands (403 PREMIUM_REQUIRED) but CAN still close and leave room', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());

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
    clockMs: () => NOW_MS,
  });

  // Create room while Premium is active
  const created = createMockReqRes({
    token: 'host-token',
    body: { contentId: 'wp_vod_1', contentType: 'VOD', contentTitle: 'Matrix', isPlaying: true },
  });
  await handlers.createWatchPartyRoom(created.req, created.res);
  assert.equal(created.res.statusCode, 200);
  const { roomId } = created.res.payload;

  // Host subscription expires / becomes inactive
  fsMock.seed(
    'users/host_uid/entitlements/premium',
    makeActivePremiumDoc({ active: false, subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED' }),
  );

  // Playback command is denied with 403 PREMIUM_REQUIRED
  const cmdCall = createMockReqRes({
    token: 'host-token',
    body: { roomId, action: 'PAUSE', playbackPosition: 10_000, isPlaying: false },
  });
  await handlers.sendPlaybackCommand(cmdCall.req, cmdCall.res);
  assert.equal(cmdCall.res.statusCode, 403);
  assert.equal(cmdCall.res.payload.error, 'PREMIUM_REQUIRED');

  // LEAVE_ROOM action is rejected as invalid command
  const invalidActionCall = createMockReqRes({
    token: 'host-token',
    body: { roomId, action: 'LEAVE_ROOM' },
  });
  await handlers.sendPlaybackCommand(invalidActionCall.req, invalidActionCall.res);
  assert.equal(invalidActionCall.res.statusCode, 400);
  assert.equal(invalidActionCall.res.payload.error, 'INVALID_COMMAND');

  // Host CAN still close their room cleanly
  const closeCall = createMockReqRes({ token: 'host-token', body: { roomId } });
  await handlers.closeWatchPartyRoom(closeCall.req, closeCall.res);
  assert.equal(closeCall.res.statusCode, 200);
  assert.equal(closeCall.res.payload.ok, true);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'CLOSED');
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}`), undefined);

  // Idempotent close retry also succeeds
  const closeRetry = createMockReqRes({ token: 'host-token', body: { roomId } });
  await handlers.closeWatchPartyRoom(closeRetry.req, closeRetry.res);
  assert.equal(closeRetry.res.statusCode, 200);
  assert.equal(closeRetry.res.payload.alreadyClosed, true);
});

test('joinWatchPartyRoom rolls back Firestore member & count when RTDB fails or room closes concurrently', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnTransaction: true });
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_join_fail', {
    roomCode: 'JN2345',
    hostId: 'host_uid',
    status: 'ACTIVE',
    maxParticipants: 10,
    participantCount: 1,
  });
  fsMock.seed('watch_party_rooms/room_join_fail/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_room_codes/JN2345', {
    roomId: 'room_join_fail',
    hostId: 'host_uid',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_join_fail', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'guest-token': {
        uid: 'guest_uid',
        name: 'Guest',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // Case 1: RTDB throws -> Firestore member rolled back cleanly
  const failJoin = createMockReqRes({ token: 'guest-token', body: { roomCode: 'JN2345' } });
  await handlers.joinWatchPartyRoom(failJoin.req, failJoin.res);
  assert.equal(failJoin.res.statusCode, 500);
  assert.equal(failJoin.res.payload.error, 'JOIN_ROOM_FAILED');
  assert.equal(fsMock.docs.get('watch_party_rooms/room_join_fail').participantCount, 1);
  assert.equal(fsMock.docs.has('watch_party_rooms/room_join_fail/participants/guest_uid'), false);

  // Case 2: RTDB room removed concurrently before RTDB tx -> NEVER resurrects RTDB room; returns 410 ROOM_CLOSED
  rtdbMock.flags.failOnTransaction = false;
  rtdbMock.setAt('watch_party_rtdb/rooms/room_join_fail', null);
  const closedJoin = createMockReqRes({ token: 'guest-token', body: { roomCode: 'JN2345' } });
  await handlers.joinWatchPartyRoom(closedJoin.req, closedJoin.res);
  assert.equal(closedJoin.res.statusCode, 410);
  assert.equal(closedJoin.res.payload.error, 'ROOM_CLOSED');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_join_fail'), undefined);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_join_fail').participantCount, 1);
  assert.equal(fsMock.docs.has('watch_party_rooms/room_join_fail/participants/guest_uid'), false);
});

test('concurrent joins preserve accurate participantCount and enforce MAX_PARTICIPANTS capacity', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_cap', {
    roomCode: 'CAP234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    maxParticipants: 4,
    participantCount: 1,
  });
  fsMock.seed('watch_party_rooms/room_cap/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_room_codes/CAP234', {
    roomId: 'room_cap',
    hostId: 'host_uid',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_cap', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const tokens = {};
  for (let i = 1; i <= 5; i += 1) {
    tokens[`guest_${i}`] = {
      uid: `guest_${i}`,
      name: `Guest ${i}`,
      firebase: { sign_in_provider: 'google.com' },
    };
  }

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin(tokens),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const calls = [1, 2, 3, 4, 5].map((i) =>
    createMockReqRes({ token: `guest_${i}`, body: { roomCode: 'CAP234' } }),
  );
  await Promise.all(calls.map((c) => handlers.joinWatchPartyRoom(c.req, c.res)));

  const okCount = calls.filter((c) => c.res.statusCode === 200).length;
  const fullCount = calls.filter(
    (c) => c.res.statusCode === 409 && c.res.payload.error === 'ROOM_FULL',
  ).length;
  assert.equal(okCount, 3);
  assert.equal(fullCount, 2);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_cap').participantCount, 4);
});

test('closeWatchPartyRoom and leaveWatchPartyRoom NEVER delete a reused room code belonging to a newer room', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_old', {
    roomCode: 'REUSE2',
    hostId: 'host_old',
    status: 'ACTIVE',
    participantCount: 1,
  });
  fsMock.seed('watch_party_rooms/room_old/participants/host_old', { role: 'HOST' });
  // Code REUSE2 is now owned by room_new!
  fsMock.seed('watch_party_room_codes/REUSE2', {
    roomId: 'room_new',
    hostId: 'host_new',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_old', {
    meta: { status: 'ACTIVE', hostId: 'host_old' },
    members: { host_old: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'old-host-token': {
        uid: 'host_old',
        name: 'Old Host',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const closeCall = createMockReqRes({ token: 'old-host-token', body: { roomId: 'room_old' } });
  await handlers.closeWatchPartyRoom(closeCall.req, closeCall.res);
  assert.equal(closeCall.res.statusCode, 200);
  // Newer room's code document MUST remain intact!
  assert.equal(fsMock.docs.has('watch_party_room_codes/REUSE2'), true);
  assert.equal(fsMock.docs.get('watch_party_room_codes/REUSE2').roomId, 'room_new');

  // Same guarantee on leaveWatchPartyRoom
  const leaveCall = createMockReqRes({ token: 'old-host-token', body: { roomId: 'room_old' } });
  await handlers.leaveWatchPartyRoom(leaveCall.req, leaveCall.res);
  assert.equal(leaveCall.res.statusCode, 200);
  assert.equal(fsMock.docs.has('watch_party_room_codes/REUSE2'), true);
  assert.equal(fsMock.docs.get('watch_party_room_codes/REUSE2').roomId, 'room_new');
});

test('leaveWatchPartyRoom supports retry after transient RTDB cleanup failure without double-decrementing participantCount', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnUpdate: true });
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_retry', {
    roomCode: 'RTY234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_rooms/room_retry/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_rooms/room_retry/participants/member_uid', { role: 'MEMBER' });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_retry', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'member-token': {
        uid: 'member_uid',
        name: 'Member',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // First attempt: Firestore commits leave, RTDB cleanup throws 500
  const first = createMockReqRes({ token: 'member-token', body: { roomId: 'room_retry' } });
  await handlers.leaveWatchPartyRoom(first.req, first.res);
  assert.equal(first.res.statusCode, 500);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_retry').participantCount, 1);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_retry/members/member_uid'), true);

  // Retry after RTDB recovers: cleans RTDB cleanly WITHOUT double-decrementing participantCount!
  rtdbMock.flags.failOnUpdate = false;
  const retry = createMockReqRes({ token: 'member-token', body: { roomId: 'room_retry' } });
  await handlers.leaveWatchPartyRoom(retry.req, retry.res);
  assert.equal(retry.res.statusCode, 200);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_retry').participantCount, 1);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_retry/members/member_uid'), undefined);
});

test('sendPlaybackCommand concurrent with room close aborts RTDB tx (410 ROOM_CLOSED) and never resurrects RTDB room', async () => {
  const fsMock = createMockFirestore();
  let rtdbMock;
  rtdbMock = createMockRtdb({
    onBeforeTransaction: async () => {
      // Simulate closeWatchPartyRoom wiping RTDB room right after Firestore check
      rtdbMock.setAt('watch_party_rtdb/rooms/room_race', null);
    },
  });
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  fsMock.seed('watch_party_rooms/room_race', {
    roomCode: 'RAC234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 1,
    contentId: 'wp_vod_1',
    contentType: 'VOD',
    contentTitle: 'Movie 1',
    lastCommandSequence: 1,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_race', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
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
    clockMs: () => NOW_MS,
  });

  const { req, res } = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_race', action: 'PAUSE', playbackPosition: 2000, isPlaying: false },
  });
  await handlers.sendPlaybackCommand(req, res);

  assert.equal(res.statusCode, 410);
  assert.equal(res.payload.error, 'ROOM_CLOSED');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_race'), undefined);
});

test('sendPlaybackCommand prunes synchronizationEvents atomically to <= 50 and blocks stale CONTENT_CHANGE overwrite', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  fsMock.seed('watch_party_rooms/room_sync', {
    roomCode: 'SYN234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
    contentId: 'wp_vod_newer',
    contentType: 'VOD',
    contentTitle: 'Newer Movie',
    lastCommandSequence: 60,
  });

  const seedEvents = {};
  for (let i = 1; i <= 55; i += 1) {
    seedEvents[`evt_seed_${String(i).padStart(3, '0')}`] = { commandSequence: i };
  }
  rtdbMock.setAt('watch_party_rtdb/rooms/room_sync', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, guest_uid: true },
    playbackState: { commandSequence: 55 },
    synchronizationEvents: seedEvents,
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
    clockMs: () => NOW_MS,
  });

  // Command produces commandSequence = 56 (which is <= Firestore's lastCommandSequence = 60)
  const staleContentChange = createMockReqRes({
    token: 'host-token',
    body: {
      roomId: 'room_sync',
      action: 'CONTENT_CHANGE',
      contentId: 'wp_vod_older',
      contentType: 'VOD',
      contentTitle: 'Older Movie',
      playbackPosition: 0,
      isPlaying: true,
    },
  });
  await handlers.sendPlaybackCommand(staleContentChange.req, staleContentChange.res);

  assert.equal(staleContentChange.res.statusCode, 200);
  assert.equal(staleContentChange.res.payload.commandSequence, 56);

  // Pruned atomically BEFORE 200 response -> strictly <= 50 events retained
  const eventsAfter = rtdbMock.getAt('watch_party_rtdb/rooms/room_sync/synchronizationEvents');
  assert.equal(Object.keys(eventsAfter).length, WATCH_PARTY_CONFIG.MAX_SYNC_EVENTS_RETAINED);
  const maxSeq = Math.max(...Object.values(eventsAfter).map((e) => e.commandSequence));
  assert.equal(maxSeq, 56);

  // Firestore newer content (lastCommandSequence=60) MUST NOT be overwritten by seq=56!
  assert.equal(fsMock.docs.get('watch_party_rooms/room_sync').contentId, 'wp_vod_newer');
  assert.equal(fsMock.docs.get('watch_party_rooms/room_sync').contentTitle, 'Newer Movie');
});

test('sendWatchPartyMessage atomically rejects non-member or closed room without creating a message document', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_chat', {
    roomCode: 'CHT234',
    hostId: 'host_uid',
    status: 'CLOSED',
    participantCount: 0,
  });
  fsMock.seed('watch_party_rooms/room_chat/participants/member_uid', {
    role: 'MEMBER',
    displayName: 'Member',
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'member-token': {
        uid: 'member_uid',
        name: 'Member',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const closedChat = createMockReqRes({
    token: 'member-token',
    body: { roomId: 'room_chat', text: 'Still here?' },
  });
  await handlers.sendWatchPartyMessage(closedChat.req, closedChat.res);
  assert.equal(closedChat.res.statusCode, 410);
  assert.equal(closedChat.res.payload.error, 'ROOM_CLOSED');

  const msgDocs = [...fsMock.docs.keys()].filter((k) =>
    k.startsWith('watch_party_rooms/room_chat/messages/'),
  );
  assert.equal(msgDocs.length, 0);
});
