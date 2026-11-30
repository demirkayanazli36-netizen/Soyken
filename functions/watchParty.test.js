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
  computeCleanupBackoffMs,
  computeEligibleAtMs,
  buildCloseCleanupTaskId,
  buildLeaveCleanupTaskId,
  isValidCleanupTaskPayload,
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

  // Verify all 6 HTTP Watch Party functions + scheduled reconciler are wired and exported from index.js
  for (const fnName of [
    'createWatchPartyRoom',
    'joinWatchPartyRoom',
    'leaveWatchPartyRoom',
    'closeWatchPartyRoom',
    'sendPlaybackCommand',
    'sendWatchPartyMessage',
    'reconcileWatchPartyCleanup',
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
  let queryCount = 0;
  let failTransactionPredicate = null;
  let failGetPathPredicate = null;
  let failSetPathPredicate = null;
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
        if (typeof failSetPathPredicate === 'function' && failSetPathPredicate(path)) {
          throw new Error(`SIMULATED_FIRESTORE_SET_ERROR:${path}`);
        }
        writeCount += 1;
        if (opts?.merge && docs.has(path)) {
          docs.set(path, { ...docs.get(path), ...structuredClone(data) });
        } else {
          docs.set(path, structuredClone(data));
        }
      },
      async update(data) {
        if (typeof failSetPathPredicate === 'function' && failSetPathPredicate(path)) {
          throw new Error(`SIMULATED_FIRESTORE_UPDATE_ERROR:${path}`);
        }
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

  function makeQuery(colPath, filters = [], maxLimit = Infinity, orderBySpec = null) {
    return {
      where(field, op, value) {
        return makeQuery(colPath, [...filters, { field, op, value }], maxLimit, orderBySpec);
      },
      orderBy(field, direction = 'asc') {
        return makeQuery(colPath, filters, maxLimit, { field, direction });
      },
      limit(n) {
        return makeQuery(colPath, filters, n, orderBySpec);
      },
      async get() {
        queryCount += 1;
        const prefix = `${colPath}/`;
        const matched = [];
        for (const [docPath, rawData] of docs.entries()) {
          if (!docPath.startsWith(prefix)) continue;
          const rel = docPath.slice(prefix.length);
          if (rel.includes('/')) continue; // direct children only
          const ok = filters.every(({ field, op, value }) => {
            const actual = rawData?.[field];
            if (op === '==') return actual === value;
            // Match Firestore range semantics: absent/null/non-numeric values NEVER match numeric range filters
            if (typeof actual !== 'number' || !Number.isFinite(actual)) return false;
            if (op === '<=') return actual <= value;
            if (op === '<') return actual < value;
            if (op === '>=') return actual >= value;
            if (op === '>') return actual > value;
            return false;
          });
          if (ok) {
            matched.push({ docPath, rawData });
          }
        }
        if (orderBySpec) {
          const dir = orderBySpec.direction === 'desc' ? -1 : 1;
          matched.sort((a, b) => {
            const av = a.rawData?.[orderBySpec.field];
            const bv = b.rawData?.[orderBySpec.field];
            if (av === bv) return a.docPath.localeCompare(b.docPath);
            if (av === undefined || av === null) return 1;
            if (bv === undefined || bv === null) return -1;
            return av < bv ? -dir : dir;
          });
        }
        const sliced = matched.slice(0, maxLimit).map((m) => makeSnap(m.docPath));
        return { docs: sliced, empty: sliced.length === 0, size: sliced.length };
      },
    };
  }

  function makeCollectionRef(colPath) {
    return {
      doc(docId) {
        const id = docId || `auto_doc_${++autoIdSeq}`;
        return makeDocRef(`${colPath}/${id}`);
      },
      where(field, op, value) {
        return makeQuery(colPath, [{ field, op, value }]);
      },
      limit(n) {
        return makeQuery(colPath, [], n);
      },
      async get() {
        return makeQuery(colPath).get();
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
        // Validate write predicates BEFORE applying any op so tx stays atomic on failure
        for (const op of ops) {
          if (
            (op.type === 'set' || op.type === 'update') &&
            typeof failSetPathPredicate === 'function' &&
            failSetPathPredicate(op.ref.path)
          ) {
            throw new Error(`SIMULATED_FIRESTORE_TX_WRITE_ERROR:${op.ref.path}`);
          }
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
      });
      txQueue = run.catch(() => {});
      return run;
    },
  };

  return {
    db,
    docs,
    getWriteCount: () => writeCount,
    getQueryCount: () => queryCount,
    resetWriteCount: () => {
      writeCount = 0;
      queryCount = 0;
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
    failSetWhen(predicate) {
      failSetPathPredicate = predicate;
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

  function pruneRtdbNulls(val) {
    if (val === null || val === undefined) return undefined;
    if (typeof val !== 'object') return val;
    if (Array.isArray(val)) {
      return val.map(pruneRtdbNulls).filter((item) => item !== undefined);
    }
    const out = {};
    for (const [k, v] of Object.entries(val)) {
      const cleaned = pruneRtdbNulls(v);
      if (cleaned !== undefined) {
        out[k] = cleaned;
      }
    }
    return Object.keys(out).length > 0 ? out : undefined;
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
    const pruned = pruneRtdbNulls(value);
    if (pruned === undefined) {
      delete cur[leaf];
    } else {
      cur[leaf] = structuredClone(pruned);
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
  const rtdbMock = createMockRtdb({ failOnTransaction: true });
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_retry', {
    roomCode: 'RTY234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
    membershipSeq: 2,
  });
  fsMock.seed('watch_party_rooms/room_retry/participants/host_uid', {
    role: 'HOST',
    membershipVersion: 1,
  });
  fsMock.seed('watch_party_rooms/room_retry/participants/member_uid', {
    role: 'MEMBER',
    membershipVersion: 2,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_retry', {
    meta: {
      status: 'ACTIVE',
      hostId: 'host_uid',
      memberVersions: { host_uid: 1, member_uid: 2 },
    },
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

  // First attempt: Firestore commits leave + durable task, RTDB revocation throws -> 500 (NEVER 200)
  const first = createMockReqRes({ token: 'member-token', body: { roomId: 'room_retry' } });
  await handlers.leaveWatchPartyRoom(first.req, first.res);
  assert.equal(first.res.statusCode, 500);
  assert.equal(first.res.payload.cleanupPending, true);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_retry').participantCount, 1);
  const retryTaskPath = `watch_party_cleanup_tasks/${buildLeaveCleanupTaskId('room_retry', 'member_uid')}`;
  assert.equal(fsMock.docs.get(retryTaskPath).status, 'PENDING');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_retry/members/member_uid'), true);

  // Retry after RTDB recovers: revokes RTDB cleanly WITHOUT double-decrementing participantCount!
  rtdbMock.flags.failOnTransaction = false;
  const retry = createMockReqRes({ token: 'member-token', body: { roomId: 'room_retry' } });
  await handlers.leaveWatchPartyRoom(retry.req, retry.res);
  assert.equal(retry.res.statusCode, 200);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_retry').participantCount, 1);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_retry/members/member_uid'), undefined);
  assert.equal(fsMock.docs.has(retryTaskPath), false);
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

// ---------------------------------------------------------------------------
// Final Security Hardening Tests: Fail-Closed Auth/Meta, CLOSING State,
// Fenced Revocation, Durable Cleanup Queue, Crash Recovery & Concurrency
// ---------------------------------------------------------------------------

test('missing firebase claim or empty sign_in_provider is rejected with 401 UNAUTHENTICATED across all endpoints', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'no-firebase-token': { uid: 'u1' },
      'empty-provider-token': { uid: 'u2', firebase: { sign_in_provider: '' } },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  for (const token of ['no-firebase-token', 'empty-provider-token']) {
    for (const [fnName, body] of [
      ['createWatchPartyRoom', { contentId: 'c1', contentTitle: 'X' }],
      ['joinWatchPartyRoom', { roomCode: 'AB23CD' }],
      ['leaveWatchPartyRoom', { roomId: 'room1' }],
      ['closeWatchPartyRoom', { roomId: 'room1' }],
      ['sendPlaybackCommand', { roomId: 'room1', action: 'PLAY' }],
      ['sendWatchPartyMessage', { roomId: 'room1', text: 'Hi' }],
    ]) {
      const { req, res } = createMockReqRes({ token, body });
      await handlers[fnName](req, res);
      assert.equal(res.statusCode, 401, `${fnName} must reject missing provider (${token})`);
      assert.equal(res.payload.error, 'UNAUTHENTICATED');
    }
  }
});

test('RTDB room missing meta or in CLOSING state fails closed on join, playback, and chat', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  // Room A: Firestore ACTIVE, RTDB missing meta
  fsMock.seed('watch_party_rooms/room_no_meta', {
    roomCode: 'NOMET2',
    hostId: 'host_uid',
    status: 'ACTIVE',
    maxParticipants: 10,
    participantCount: 1,
    membershipSeq: 1,
  });
  fsMock.seed('watch_party_rooms/room_no_meta/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_room_codes/NOMET2', { roomId: 'room_no_meta', active: true });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_no_meta', {
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  // Room B: Firestore CLOSING
  fsMock.seed('watch_party_rooms/room_closing', {
    roomCode: 'CLOS23',
    hostId: 'host_uid',
    status: 'CLOSING',
    maxParticipants: 10,
    participantCount: 1,
  });
  fsMock.seed('watch_party_rooms/room_closing/participants/host_uid', { role: 'HOST' });
  fsMock.seed('watch_party_room_codes/CLOS23', { roomId: 'room_closing', active: true });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_closing', {
    meta: { status: 'CLOSING', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': { uid: 'host_uid', name: 'Host', firebase: { sign_in_provider: 'google.com' } },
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

  // Missing meta blocks join & playback fail-closed (410 ROOM_CLOSED) and rolls back Firestore join
  const joinNoMeta = createMockReqRes({ token: 'guest-token', body: { roomCode: 'NOMET2' } });
  await handlers.joinWatchPartyRoom(joinNoMeta.req, joinNoMeta.res);
  assert.equal(joinNoMeta.res.statusCode, 410);
  assert.equal(joinNoMeta.res.payload.error, 'ROOM_CLOSED');
  assert.equal(fsMock.docs.has('watch_party_rooms/room_no_meta/participants/guest_uid'), false);

  const cmdNoMeta = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_no_meta', action: 'PAUSE', playbackPosition: 1000, isPlaying: false },
  });
  await handlers.sendPlaybackCommand(cmdNoMeta.req, cmdNoMeta.res);
  assert.equal(cmdNoMeta.res.statusCode, 410);
  assert.equal(cmdNoMeta.res.payload.error, 'ROOM_CLOSED');

  // CLOSING room blocks join, playback, and chat (410 ROOM_CLOSED)
  const joinClosing = createMockReqRes({ token: 'guest-token', body: { roomCode: 'CLOS23' } });
  await handlers.joinWatchPartyRoom(joinClosing.req, joinClosing.res);
  assert.equal(joinClosing.res.statusCode, 410);

  const cmdClosing = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_closing', action: 'PAUSE', playbackPosition: 1000, isPlaying: false },
  });
  await handlers.sendPlaybackCommand(cmdClosing.req, cmdClosing.res);
  assert.equal(cmdClosing.res.statusCode, 410);

  const chatClosing = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_closing', text: 'Should fail' },
  });
  await handlers.sendWatchPartyMessage(chatClosing.req, chatClosing.res);
  assert.equal(chatClosing.res.statusCode, 410);
});

test('closeWatchPartyRoom NEVER reports 200 on RTDB failure; stays CLOSING with PENDING task and completes cleanly on retry', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnRemove: true });
  const { logger } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_close_fail', {
    roomCode: 'CLF234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_room_codes/CLF234', {
    roomId: 'room_close_fail',
    hostId: 'host_uid',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_close_fail', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, guest_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': { uid: 'host_uid', name: 'Host', firebase: { sign_in_provider: 'google.com' } },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // Attempt 1: RTDB remove fails -> MUST return 500, NEVER 200; room stays CLOSING; task PENDING
  const first = createMockReqRes({ token: 'host-token', body: { roomId: 'room_close_fail' } });
  await handlers.closeWatchPartyRoom(first.req, first.res);
  assert.equal(first.res.statusCode, 500);
  assert.equal(first.res.payload.error, 'CLOSE_ROOM_FAILED');
  assert.equal(first.res.payload.cleanupPending, true);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_close_fail').status, 'CLOSING');
  assert.equal(fsMock.docs.has('watch_party_room_codes/CLF234'), false);
  const closeFailTaskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_close_fail')}`;
  const taskDoc = fsMock.docs.get(closeFailTaskPath);
  assert.equal(taskDoc.status, 'PENDING');
  assert.equal(taskDoc.taskType, 'CLOSE_ROOM');
  assert.match(taskDoc.lastError, /SIMULATED_RTDB_REMOVE_FAILURE/);
  // Even though remove() failed, atomic step 1 already flipped RTDB meta.status=CLOSING & wiped members!
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_close_fail/meta/status'), 'CLOSING');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_close_fail/members'), undefined);

  // Attempt 2 after RTDB recovers: succeeds, removes RTDB, transitions CLOSING -> CLOSED, clears task
  rtdbMock.flags.failOnRemove = false;
  const second = createMockReqRes({ token: 'host-token', body: { roomId: 'room_close_fail' } });
  await handlers.closeWatchPartyRoom(second.req, second.res);
  assert.equal(second.res.statusCode, 200);
  assert.equal(second.res.payload.ok, true);
  assert.equal(second.res.payload.alreadyClosed, false);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_close_fail').status, 'CLOSED');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_close_fail'), undefined);
  assert.equal(fsMock.docs.has(closeFailTaskPath), false);

  // Attempt 3: idempotent retry returns alreadyClosed: true
  const third = createMockReqRes({ token: 'host-token', body: { roomId: 'room_close_fail' } });
  await handlers.closeWatchPartyRoom(third.req, third.res);
  assert.equal(third.res.statusCode, 200);
  assert.equal(third.res.payload.alreadyClosed, true);
});

test('getRtdb() returning null or undefined fails closed with 503 RTDB_NOT_CONFIGURED on close and leave', async () => {
  for (const rtdbValue of [null, undefined]) {
    const fsMock = createMockFirestore();
    const { logger } = createMockLogger();

    fsMock.seed('watch_party_rooms/room_no_rtdb', {
      roomCode: 'NRT234',
      hostId: 'host_uid',
      status: 'ACTIVE',
      participantCount: 2,
    });
    fsMock.seed('watch_party_rooms/room_no_rtdb/participants/member_uid', { role: 'MEMBER' });
    fsMock.resetWriteCount();

    const handlers = createWatchPartyHandlers({
      admin: createMockAdmin({
        'host-token': { uid: 'host_uid', firebase: { sign_in_provider: 'google.com' } },
        'member-token': { uid: 'member_uid', firebase: { sign_in_provider: 'google.com' } },
      }),
      db: fsMock.db,
      fieldValue: MOCK_FIELD_VALUE,
      getRtdbOverride: () => rtdbValue,
      loggerOverride: logger,
      clockMs: () => NOW_MS,
    });

    const closeRes = createMockReqRes({ token: 'host-token', body: { roomId: 'room_no_rtdb' } });
    await handlers.closeWatchPartyRoom(closeRes.req, closeRes.res);
    assert.equal(closeRes.res.statusCode, 503);
    assert.equal(closeRes.res.payload.error, 'RTDB_NOT_CONFIGURED');

    const leaveRes = createMockReqRes({ token: 'member-token', body: { roomId: 'room_no_rtdb' } });
    await handlers.leaveWatchPartyRoom(leaveRes.req, leaveRes.res);
    assert.equal(leaveRes.res.statusCode, 503);
    assert.equal(leaveRes.res.payload.error, 'RTDB_NOT_CONFIGURED');

    // ZERO Firestore mutations when RTDB is unconfigured
    assert.equal(fsMock.getWriteCount(), 0);
    await assert.rejects(() => handlers.processPendingCleanupTasks(), /RTDB_NOT_CONFIGURED/);
  }
});

test('cleanup task write failure is never swallowed (logs error and fails closed without false 200)', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger, logs } = createMockLogger();

  fsMock.seed('watch_party_rooms/room_task_err', {
    roomCode: 'TSK234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_rooms/room_task_err/participants/member_uid', {
    role: 'MEMBER',
    membershipVersion: 2,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_task_err', {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1, member_uid: 2 } },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 1 },
  });

  // Case A: Phase 1 fails when writing watch_party_cleanup_tasks/*
  fsMock.failSetWhen((p) => p.startsWith('watch_party_cleanup_tasks/'));

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': { uid: 'host_uid', firebase: { sign_in_provider: 'google.com' } },
      'member-token': { uid: 'member_uid', firebase: { sign_in_provider: 'google.com' } },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const closeFail = createMockReqRes({ token: 'host-token', body: { roomId: 'room_task_err' } });
  await handlers.closeWatchPartyRoom(closeFail.req, closeFail.res);
  assert.equal(closeFail.res.statusCode, 500);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_task_err').status, 'ACTIVE');

  // Case B: Phase 1 succeeds, Phase 2 RTDB fails, AND recording failure metadata on task ALSO fails
  let blockMetaWrite = false;
  fsMock.failSetWhen((p) => blockMetaWrite && p.startsWith('watch_party_cleanup_tasks/'));
  rtdbMock.flags.failOnTransaction = true;
  // Turn on metadata failure only after Phase 1 transaction starts (using RTDB hook)
  const rtdbWithHook = createMockRtdb({
    failOnTransaction: true,
    onBeforeTransaction: async () => {
      blockMetaWrite = true;
    },
  });
  rtdbWithHook.setAt('watch_party_rtdb/rooms/room_task_err', {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1, member_uid: 2 } },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlersB = createWatchPartyHandlers({
    admin: createMockAdmin({
      'member-token': { uid: 'member_uid', firebase: { sign_in_provider: 'google.com' } },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbWithHook.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const leaveFail = createMockReqRes({ token: 'member-token', body: { roomId: 'room_task_err' } });
  await handlersB.leaveWatchPartyRoom(leaveFail.req, leaveFail.res);
  assert.equal(leaveFail.res.statusCode, 500);
  assert.equal(
    logs.error.some((e) => e.msg.includes('WatchParty cleanup task failure metadata write failed')),
    true,
  );
});

test('stale leave cleanup NEVER deletes a newer rejoin, and delayed old join NEVER resurrects a revoked leave', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnTransaction: false });
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': { uid: 'host_uid', name: 'Host', firebase: { sign_in_provider: 'google.com' } },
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

  // 1. Create room (membershipSeq=1) and member joins (membershipVersion=2)
  const created = createMockReqRes({
    token: 'host-token',
    body: { contentId: 'wp_vod_1', contentType: 'VOD', contentTitle: 'Film', isPlaying: true },
  });
  await handlers.createWatchPartyRoom(created.req, created.res);
  const { roomId, roomCode } = created.res.payload;

  const join1 = createMockReqRes({ token: 'member-token', body: { roomCode } });
  await handlers.joinWatchPartyRoom(join1.req, join1.res);
  assert.equal(join1.res.statusCode, 200);
  assert.equal(
    rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/meta/memberVersions/member_uid`),
    2,
  );

  // 2. Member leaves (v=2) while RTDB is down -> durable task targetVersion=2 created
  rtdbMock.flags.failOnTransaction = true;
  const leave1 = createMockReqRes({ token: 'member-token', body: { roomId } });
  await handlers.leaveWatchPartyRoom(leave1.req, leave1.res);
  assert.equal(leave1.res.statusCode, 500);
  const staleLeaveTaskPath = `watch_party_cleanup_tasks/${buildLeaveCleanupTaskId(roomId, 'member_uid')}`;
  const staleTaskSnapshot = structuredClone(fsMock.docs.get(staleLeaveTaskPath));
  assert.equal(staleTaskSnapshot.targetVersion, 2);

  // 3. RTDB recovers and member REJOINS -> gets newer membershipVersion=3
  rtdbMock.flags.failOnTransaction = false;
  const rejoin = createMockReqRes({ token: 'member-token', body: { roomCode } });
  await handlers.joinWatchPartyRoom(rejoin.req, rejoin.res);
  assert.equal(rejoin.res.statusCode, 200);
  assert.equal(
    rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/meta/memberVersions/member_uid`),
    3,
  );
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/members/member_uid`), true);

  // 4. Simulate an in-flight stale cleanup task (targetVersion=2) running AFTER rejoin (v=3) and backoff window
  fsMock.seed(staleLeaveTaskPath, {
    ...staleTaskSnapshot,
    nextAttemptAtMs: 0,
    leaseExpiresAtMs: 0,
    eligibleAtMs: 0,
  });
  const reconcileSummary = await handlers.processPendingCleanupTasks();
  assert.equal(reconcileSummary.skippedStale, 1);
  // Newer membership (v=3) MUST stay intact in BOTH Firestore and RTDB!
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/members/member_uid`), true);
  assert.equal(
    rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/meta/memberVersions/member_uid`),
    3,
  );
  assert.equal(fsMock.docs.has(`watch_party_rooms/${roomId}/participants/member_uid`), true);

  // 5. Reverse race: delayed join (v=4) pauses before RTDB while leave (v=4) revokes RTDB first
  const revokingRtdb = createMockRtdb({
    onBeforeTransaction: async () => {
      // Simulate leave(v=4) having already revoked version 4 in RTDB
      revokingRtdb.setAt(
        `watch_party_rtdb/rooms/${roomId}/meta/revokedMemberVersions/member_uid`,
        4,
      );
    },
  });
  revokingRtdb.setAt(`watch_party_rtdb/rooms/${roomId}`, {
    meta: {
      status: 'ACTIVE',
      hostId: 'host_uid',
      memberVersions: { host_uid: 1 },
      revokedMemberVersions: {},
    },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });
  fsMock.docs.delete(`watch_party_rooms/${roomId}/participants/member_uid`);
  fsMock.docs.get(`watch_party_rooms/${roomId}`).participantCount = 1;
  fsMock.docs.get(`watch_party_rooms/${roomId}`).membershipSeq = 3; // next join gets v=4

  const handlersRev = createWatchPartyHandlers({
    admin: createMockAdmin({
      'member-token': {
        uid: 'member_uid',
        name: 'Member',
        firebase: { sign_in_provider: 'google.com' },
      },
    }),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => revokingRtdb.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const delayedJoin = createMockReqRes({ token: 'member-token', body: { roomCode } });
  await handlersRev.joinWatchPartyRoom(delayedJoin.req, delayedJoin.res);
  assert.equal(delayedJoin.res.statusCode, 409);
  assert.equal(delayedJoin.res.payload.error, 'JOIN_SUPERSEDED');
  assert.equal(revokingRtdb.getAt(`watch_party_rtdb/rooms/${roomId}/members/member_uid`), undefined);
  assert.equal(fsMock.docs.has(`watch_party_rooms/${roomId}/participants/member_uid`), false);
});

test('concurrent close, join, and playback commands never reactivate or resurrect a closing room', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  fsMock.seed('users/host_uid/entitlements/premium', makeActivePremiumDoc());
  fsMock.seed('watch_party_rooms/room_concur', {
    roomCode: 'CNC234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    maxParticipants: 10,
    participantCount: 1,
    membershipSeq: 1,
    contentId: 'wp_vod_1',
    contentType: 'VOD',
    contentTitle: 'Film',
    lastCommandSequence: 1,
  });
  fsMock.seed('watch_party_rooms/room_concur/participants/host_uid', {
    role: 'HOST',
    membershipVersion: 1,
  });
  fsMock.seed('watch_party_room_codes/CNC234', {
    roomId: 'room_concur',
    hostId: 'host_uid',
    active: true,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_concur', {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1 } },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({
      'host-token': { uid: 'host_uid', name: 'Host', firebase: { sign_in_provider: 'google.com' } },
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

  const closeCall = createMockReqRes({ token: 'host-token', body: { roomId: 'room_concur' } });
  const joinCall = createMockReqRes({ token: 'guest-token', body: { roomCode: 'CNC234' } });
  const cmdCall = createMockReqRes({
    token: 'host-token',
    body: { roomId: 'room_concur', action: 'PAUSE', playbackPosition: 5000, isPlaying: false },
  });

  await Promise.all([
    handlers.closeWatchPartyRoom(closeCall.req, closeCall.res),
    handlers.joinWatchPartyRoom(joinCall.req, joinCall.res),
    handlers.sendPlaybackCommand(cmdCall.req, cmdCall.res),
  ]);

  assert.equal(closeCall.res.statusCode, 200);
  // Final state MUST be CLOSED in Firestore and completely deleted in RTDB (zero resurrection)
  assert.equal(fsMock.docs.get('watch_party_rooms/room_concur').status, 'CLOSED');
  assert.equal(fsMock.docs.has('watch_party_room_codes/CNC234'), false);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_concur'), undefined);
  assert.equal(
    fsMock.docs.has(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_concur')}`),
    false,
  );
});

test('simulated mid-execution crash between Firestore and RTDB is safely reconciled by processPendingCleanupTasks', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  const closeCrashTaskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_crash_close')}`;
  const leaveCrashTaskPath = `watch_party_cleanup_tasks/${buildLeaveCleanupTaskId('room_crash_leave', 'member_uid')}`;

  // Scenario 1: Function crashed right after closeWatchPartyRoom Phase 1 (inline lease expired)
  fsMock.seed('watch_party_rooms/room_crash_close', {
    roomCode: 'CRS234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 2,
    rtdbCleanupState: 'PENDING',
  });
  fsMock.seed(closeCrashTaskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: 'room_crash_close',
    requestedBy: 'host_uid',
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 1,
    leaseOwner: 'crashed_inline_close',
    leaseExpiresAtMs: NOW_MS - 1000,
    nextAttemptAtMs: 0,
    eligibleAtMs: NOW_MS - 1000,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_crash_close', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 3 },
  });

  // Scenario 2: Function crashed right after leaveWatchPartyRoom Phase 1 (inline lease expired)
  fsMock.seed('watch_party_rooms/room_crash_leave', {
    roomCode: 'CRL234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 1, // Already decremented in Phase 1
    membershipSeq: 2,
    rtdbCleanupPending: { member_uid: 2 },
  });
  fsMock.seed('watch_party_rooms/room_crash_leave/participants/host_uid', {
    role: 'HOST',
    membershipVersion: 1,
  });
  fsMock.seed(leaveCrashTaskPath, {
    taskType: 'REVOKE_MEMBER',
    roomId: 'room_crash_leave',
    uid: 'member_uid',
    targetVersion: 2,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 1,
    leaseOwner: 'crashed_inline_leave',
    leaseExpiresAtMs: NOW_MS - 1000,
    nextAttemptAtMs: 0,
    eligibleAtMs: NOW_MS - 1000,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_crash_leave', {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1, member_uid: 2 } },
    members: { host_uid: true, member_uid: true },
    presence: { member_uid: { online: true } },
    connectionStatus: { member_uid: { state: 'ONLINE' } },
    playbackState: { commandSequence: 2 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks();
  assert.equal(summary.processed, 2);
  assert.equal(summary.succeeded, 2);
  assert.equal(summary.failed, 0);

  // Crash-close reconciled cleanly
  assert.equal(fsMock.docs.get('watch_party_rooms/room_crash_close').status, 'CLOSED');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_crash_close'), undefined);
  assert.equal(fsMock.docs.has(closeCrashTaskPath), false);

  // Crash-leave reconciled cleanly without double-decrementing participantCount
  assert.equal(fsMock.docs.get('watch_party_rooms/room_crash_leave').participantCount, 1);
  assert.equal(
    rtdbMock.getAt('watch_party_rtdb/rooms/room_crash_leave/members/member_uid'),
    undefined,
  );
  assert.equal(
    rtdbMock.getAt('watch_party_rtdb/rooms/room_crash_leave/presence/member_uid'),
    undefined,
  );
  assert.equal(
    rtdbMock.getAt('watch_party_rtdb/rooms/room_crash_leave/connectionStatus/member_uid'),
    undefined,
  );
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_crash_leave/members/host_uid'), true);
  assert.equal(fsMock.docs.has(leaveCrashTaskPath), false);
});

test('computeCleanupBackoffMs enforces capped exponential backoff curve', () => {
  assert.equal(computeCleanupBackoffMs(1), 30_000);
  assert.equal(computeCleanupBackoffMs(2), 60_000);
  assert.equal(computeCleanupBackoffMs(3), 120_000);
  assert.equal(computeCleanupBackoffMs(4), 240_000);
  assert.equal(computeCleanupBackoffMs(5), 480_000);
  assert.equal(computeCleanupBackoffMs(6), 960_000);
  assert.equal(computeCleanupBackoffMs(7), 1_920_000);
  assert.equal(computeCleanupBackoffMs(8), 3_600_000);
  assert.equal(computeCleanupBackoffMs(20), 3_600_000);
});

test('reconcileWatchPartyCleanup is exported as a Gen 2 onSchedule function with bounded schedule/concurrency/retry config', () => {
  const indexExports = require('./index.js');
  assert.equal(typeof indexExports.reconcileWatchPartyCleanup, 'function');
  const endpoint = indexExports.reconcileWatchPartyCleanup.__endpoint;
  assert.ok(endpoint, 'Expected __endpoint metadata on onSchedule Cloud Function');
  assert.equal(endpoint.platform, 'gcfv2');
  assert.deepEqual(endpoint.region, ['us-central1']);
  assert.equal(endpoint.scheduleTrigger?.schedule, 'every 5 minutes');
  assert.equal(endpoint.scheduleTrigger?.retryConfig?.retryCount, 0);
  assert.equal(endpoint.maxInstances, 1);
  assert.equal(endpoint.timeoutSeconds, 60);
  assert.equal(endpoint.availableMemoryMb, 256);
});

test('processPendingCleanupTasks does strictly 1 Firestore query, 0 writes, and 0 RTDB calls when queue is empty', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  // Seed unrelated active rooms & dead-lettered tasks that MUST NOT be touched
  fsMock.seed('watch_party_rooms/room_healthy_1', {
    roomCode: 'HLT234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 3,
  });
  fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId('old_dead_room')}`, {
    taskType: 'CLOSE_ROOM',
    roomId: 'old_dead_room',
    status: 'DEAD_LETTER',
    taskGeneration: 1,
    attempts: 12,
    eligibleAtMs: null,
  });
  fsMock.resetWriteCount();
  rtdbMock.resetMutationCount();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks();
  assert.equal(summary.processed, 0);
  assert.equal(summary.claimed, 0);
  assert.equal(summary.succeeded, 0);
  assert.equal(summary.failed, 0);
  assert.equal(fsMock.getQueryCount(), 1);
  assert.equal(fsMock.getWriteCount(), 0);
  assert.equal(rtdbMock.getMutationCount(), 0);
});

test('concurrent processPendingCleanupTasks executions claim each task exclusively via transactional lease with zero double-processing', async () => {
  const fsMock = createMockFirestore();
  let rtdbRevokeCalls = 0;
  const rtdbMock = createMockRtdb({
    onBeforeTransaction: async () => {
      rtdbRevokeCalls += 1;
      await new Promise((r) => setTimeout(r, 15));
    },
  });
  const { logger } = createMockLogger();
  const taskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_concurrent_cleanup')}`;

  fsMock.seed('watch_party_rooms/room_concurrent_cleanup', {
    roomCode: 'CNC234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  fsMock.seed(taskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: 'room_concurrent_cleanup',
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 1,
    leaseExpiresAtMs: 0,
    nextAttemptAtMs: 0,
    eligibleAtMs: 0,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_concurrent_cleanup', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const [runA, runB] = await Promise.all([
    handlers.processPendingCleanupTasks({ workerId: 'worker_A' }),
    handlers.processPendingCleanupTasks({ workerId: 'worker_B' }),
  ]);

  assert.equal(runA.claimed + runB.claimed, 1);
  assert.equal(runA.succeeded + runB.succeeded, 1);
  assert.equal(runA.skippedLocked + runB.skippedLocked, 1);
  assert.equal(rtdbRevokeCalls, 1);
  assert.equal(fsMock.docs.get('watch_party_rooms/room_concurrent_cleanup').status, 'CLOSED');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_concurrent_cleanup'), undefined);
  assert.equal(fsMock.docs.has(taskPath), false);
});

test('processPendingCleanupTasks enforces exponential backoff, lease expiry recovery, and terminal DEAD_LETTER cap (no infinite retries)', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb({ failOnTransaction: true });
  const { logger, logs } = createMockLogger();
  let currentNowMs = NOW_MS;
  const taskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_dead_letter')}`;

  fsMock.seed('watch_party_rooms/room_dead_letter', {
    roomCode: 'DLT234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  // Seed at attempt 10 with an active lease from a crashed worker that expires at NOW_MS + 90s
  fsMock.seed(taskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: 'room_dead_letter',
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 10,
    leaseOwner: 'crashed_worker',
    leaseExpiresAtMs: NOW_MS + 90_000,
    nextAttemptAtMs: 0,
    eligibleAtMs: NOW_MS + 90_000,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_dead_letter', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => currentNowMs,
  });

  // 1) Before crashed worker lease expires -> excluded by eligibleAtMs index query (0 wasted work!)
  const lockedRun = await handlers.processPendingCleanupTasks();
  assert.equal(lockedRun.processed, 0);
  assert.equal(lockedRun.claimed, 0);

  // 2) After lease expires -> attempt 11 fails, sets exponential backoff (60 min cap) + eligibleAtMs
  currentNowMs += 95_000;
  const attempt11 = await handlers.processPendingCleanupTasks();
  assert.equal(attempt11.claimed, 1);
  assert.equal(attempt11.failed, 1);
  assert.equal(attempt11.deadLettered, 0);
  const taskAfter11 = fsMock.docs.get(taskPath);
  assert.equal(taskAfter11.status, 'PENDING');
  assert.equal(taskAfter11.attempts, 11);
  assert.equal(taskAfter11.leaseOwner, null);
  assert.equal(taskAfter11.nextAttemptAtMs, currentNowMs + 3_600_000);
  assert.equal(taskAfter11.eligibleAtMs, currentNowMs + 3_600_000);

  // 3) Run 10 minutes later (still in backoff) -> excluded by eligibleAtMs index query (0 writes!)
  currentNowMs += 10 * 60_000;
  fsMock.resetWriteCount();
  const backoffRun = await handlers.processPendingCleanupTasks();
  assert.equal(backoffRun.processed, 0);
  assert.equal(backoffRun.claimed, 0);
  assert.equal(fsMock.getQueryCount(), 1);
  assert.equal(fsMock.getWriteCount(), 0);

  // 4) Run after backoff expires -> attempt 12 (CLEANUP_MAX_ATTEMPTS) fails, moves to DEAD_LETTER, emits structured ERROR log
  currentNowMs += 55 * 60_000;
  const attempt12 = await handlers.processPendingCleanupTasks();
  assert.equal(attempt12.claimed, 1);
  assert.equal(attempt12.failed, 1);
  assert.equal(attempt12.deadLettered, 1);
  const taskAfter12 = fsMock.docs.get(taskPath);
  assert.equal(taskAfter12.status, 'DEAD_LETTER');
  assert.equal(taskAfter12.attempts, WATCH_PARTY_CONFIG.CLEANUP_MAX_ATTEMPTS);
  assert.equal(taskAfter12.nextAttemptAtMs, null);
  assert.equal(taskAfter12.eligibleAtMs, null);
  const deadLetterLog = logs.error.find((e) => e.msg === 'WATCH_PARTY_CLEANUP_DEAD_LETTER');
  assert.ok(deadLetterLog, 'Expected structured WATCH_PARTY_CLEANUP_DEAD_LETTER ERROR log');
  assert.equal(deadLetterLog.meta.alertType, 'WATCH_PARTY_CLEANUP_DEAD_LETTER');
  assert.equal(deadLetterLog.meta.reason, 'MAX_ATTEMPTS_EXCEEDED');
  assert.equal(deadLetterLog.meta.roomId, 'room_dead_letter');

  // 5) Subsequent scheduled run finds 0 PENDING tasks (zero infinite retries / zero extra cost)
  fsMock.resetWriteCount();
  const postDeadLetterRun = await handlers.processPendingCleanupTasks();
  assert.equal(postDeadLetterRun.processed, 0);
  assert.equal(fsMock.getQueryCount(), 1);
  assert.equal(fsMock.getWriteCount(), 0);
});

test('processPendingCleanupTasks moves malformed/unknown tasks to DEAD_LETTER immediately and NEVER deletes ACTIVE rooms or newer rejoined memberships', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger, logs } = createMockLogger();

  const activeCloseTaskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_active_guard')}`;
  const rejoinLeaveTaskPath = `watch_party_cleanup_tasks/${buildLeaveCleanupTaskId('room_rejoin_guard', 'member_uid')}`;

  // Case A: Stale CLOSE_ROOM pointing at an ACTIVE room -> MUST NOT touch room or RTDB
  fsMock.seed('watch_party_rooms/room_active_guard', {
    roomCode: 'ACT234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed('watch_party_room_codes/ACT234', {
    roomId: 'room_active_guard',
    hostId: 'host_uid',
    active: true,
  });
  fsMock.seed(activeCloseTaskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: 'room_active_guard',
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    eligibleAtMs: 0,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_active_guard', {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 5 },
  });

  // Case B: Stale REVOKE_MEMBER (targetVersion=2) when member already rejoined (membershipVersion=5)
  fsMock.seed('watch_party_rooms/room_rejoin_guard', {
    roomCode: 'RJN234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
    membershipSeq: 5,
    rtdbCleanupPending: { member_uid: 2 },
  });
  fsMock.seed('watch_party_rooms/room_rejoin_guard/participants/member_uid', {
    role: 'MEMBER',
    membershipVersion: 5,
  });
  fsMock.seed(rejoinLeaveTaskPath, {
    taskType: 'REVOKE_MEMBER',
    roomId: 'room_rejoin_guard',
    uid: 'member_uid',
    targetVersion: 2,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    eligibleAtMs: 0,
  });
  rtdbMock.setAt('watch_party_rtdb/rooms/room_rejoin_guard', {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1, member_uid: 5 } },
    members: { host_uid: true, member_uid: true },
    presence: { member_uid: { online: true } },
    playbackState: { commandSequence: 2 },
  });

  // Case C: Corrupted/unknown task payload -> moved immediately to DEAD_LETTER with ERROR log
  fsMock.seed('watch_party_cleanup_tasks/bad_task_1', {
    taskType: 'UNKNOWN_OP',
    roomId: 'invalid/path',
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    eligibleAtMs: 0,
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks();
  assert.equal(summary.processed, 3);
  assert.equal(summary.skippedStale, 2);
  assert.equal(summary.deadLettered, 1);
  assert.equal(summary.failed, 0);

  // ACTIVE room and its roomCode & RTDB tree remain 100% intact
  assert.equal(fsMock.docs.get('watch_party_rooms/room_active_guard').status, 'ACTIVE');
  assert.equal(fsMock.docs.has('watch_party_room_codes/ACT234'), true);
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_active_guard/meta/status'), 'ACTIVE');
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_active_guard/members/host_uid'), true);
  assert.equal(fsMock.docs.has(activeCloseTaskPath), false);

  // Rejoined member (version 5) remains 100% intact in Firestore & RTDB
  assert.equal(
    fsMock.docs.get('watch_party_rooms/room_rejoin_guard/participants/member_uid').membershipVersion,
    5,
  );
  assert.equal(rtdbMock.getAt('watch_party_rtdb/rooms/room_rejoin_guard/members/member_uid'), true);
  assert.equal(
    rtdbMock.getAt('watch_party_rtdb/rooms/room_rejoin_guard/presence/member_uid/online'),
    true,
  );
  assert.equal(fsMock.docs.has(rejoinLeaveTaskPath), false);

  // Corrupted task moved to DEAD_LETTER with structured ERROR log
  assert.equal(fsMock.docs.get('watch_party_cleanup_tasks/bad_task_1').status, 'DEAD_LETTER');
  assert.equal(
    logs.error.some(
      (e) =>
        e.msg === 'WATCH_PARTY_CLEANUP_DEAD_LETTER' &&
        e.meta.taskId === 'bad_task_1' &&
        e.meta.reason === 'INVALID_TASK_PAYLOAD',
    ),
    true,
  );
});

test('processPendingCleanupTasks clamps excessive batch limit to CLEANUP_MAX_BATCH_LIMIT (25)', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  for (let i = 1; i <= 30; i += 1) {
    const roomId = `room_batch_${i}`;
    fsMock.seed(`watch_party_rooms/${roomId}`, {
      roomCode: `B${String(i).padStart(5, '0')}`,
      hostId: 'host_uid',
      status: 'CLOSING',
      participantCount: 1,
    });
    fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`, {
      taskType: 'CLOSE_ROOM',
      roomId,
      status: 'PENDING',
      taskGeneration: 1,
      attempts: 0,
      eligibleAtMs: i,
    });
    rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}`, {
      meta: { status: 'CLOSING', hostId: 'host_uid' },
      playbackState: { commandSequence: 1 },
    });
  }

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // Even if caller requests 500, batch size is strictly bounded to CLEANUP_MAX_BATCH_LIMIT (25)
  const run1 = await handlers.processPendingCleanupTasks({ limit: 500 });
  assert.equal(run1.processed, WATCH_PARTY_CONFIG.CLEANUP_MAX_BATCH_LIMIT);
  assert.equal(run1.succeeded, WATCH_PARTY_CONFIG.CLEANUP_MAX_BATCH_LIMIT);

  // Remaining 5 tasks complete cleanly on run 2
  const run2 = await handlers.processPendingCleanupTasks({ limit: 500 });
  assert.equal(run2.processed, 5);
  assert.equal(run2.succeeded, 5);
});

// ---------------------------------------------------------------------------
// Queue Starvation, Collision-Free Task IDs, Lease/Generation Fencing & DEAD_LETTER Reprocess Tests
// ---------------------------------------------------------------------------

test('cleanup task ID builders eliminate underscore delimiter collisions and enforce fixed safe length', () => {
  const id1 = buildLeaveCleanupTaskId('a_b', 'c');
  const id2 = buildLeaveCleanupTaskId('a', 'b_c');
  assert.notEqual(id1, id2);
  assert.match(id1, /^leave_[0-9a-f]{40}$/);
  assert.match(id2, /^leave_[0-9a-f]{40}$/);

  const longRoom = 'r'.repeat(128);
  const longUid = 'u'.repeat(128);
  const longLeaveId = buildLeaveCleanupTaskId(longRoom, longUid);
  const longCloseId = buildCloseCleanupTaskId(longRoom);
  assert.equal(longLeaveId.length, 46);
  assert.equal(longCloseId.length, 46);
  assert.notEqual(longLeaveId, longCloseId);
  assert.equal(computeEligibleAtMs(100, 250), 250);
  assert.equal(computeEligibleAtMs(500, 250), 500);
  assert.equal(computeEligibleAtMs(null, undefined), 0);
});

test('first 20 tasks in backoff NEVER starve ready tasks #21-#23 (single bounded query)', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  // Seed 20 tasks in backoff (eligibleAtMs in future)
  for (let i = 1; i <= 20; i += 1) {
    const roomId = `room_backoff_${i}`;
    fsMock.seed(`watch_party_rooms/${roomId}`, {
      roomCode: `BF${String(i).padStart(4, '0')}`,
      hostId: 'host_uid',
      status: 'CLOSING',
      participantCount: 1,
    });
    fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`, {
      taskType: 'CLOSE_ROOM',
      roomId,
      status: 'PENDING',
      taskGeneration: 1,
      attempts: 3,
      leaseOwner: null,
      leaseExpiresAtMs: 0,
      nextAttemptAtMs: NOW_MS + 120_000 + i * 1000,
      eligibleAtMs: NOW_MS + 120_000 + i * 1000,
    });
  }

  // Seed 3 ready tasks AFTER the 20 backoff tasks
  for (let j = 21; j <= 23; j += 1) {
    const roomId = `room_ready_${j}`;
    fsMock.seed(`watch_party_rooms/${roomId}`, {
      roomCode: `RD${String(j).padStart(4, '0')}`,
      hostId: 'host_uid',
      status: 'CLOSING',
      participantCount: 1,
    });
    fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`, {
      taskType: 'CLOSE_ROOM',
      roomId,
      status: 'PENDING',
      taskGeneration: 1,
      attempts: 0,
      leaseOwner: null,
      leaseExpiresAtMs: 0,
      nextAttemptAtMs: 0,
      eligibleAtMs: NOW_MS - (30 - j) * 1000,
    });
    rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}`, {
      meta: { status: 'CLOSING', hostId: 'host_uid' },
      playbackState: { commandSequence: 1 },
    });
  }

  fsMock.resetWriteCount();
  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks({ limit: 20 });
  assert.equal(summary.processed, 3);
  assert.equal(summary.succeeded, 3);
  assert.equal(summary.failed, 0);
  assert.equal(fsMock.getQueryCount(), 1);

  for (let j = 21; j <= 23; j += 1) {
    const roomId = `room_ready_${j}`;
    assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'CLOSED');
    assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}`), undefined);
  }
  // Backoff tasks remain untouched & waiting
  assert.equal(
    fsMock.docs.get(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId('room_backoff_1')}`).status,
    'PENDING',
  );
});

test('first 20 tasks with active leases NEVER block ready task #21', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  for (let i = 1; i <= 20; i += 1) {
    const roomId = `room_leased_${i}`;
    fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`, {
      taskType: 'CLOSE_ROOM',
      roomId,
      status: 'PENDING',
      taskGeneration: 1,
      attempts: 1,
      leaseOwner: `other_worker_${i}`,
      leaseExpiresAtMs: NOW_MS + 60_000,
      nextAttemptAtMs: 0,
      eligibleAtMs: NOW_MS + 60_000,
    });
  }

  const readyRoomId = 'room_ready_past_leases';
  const readyTaskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId(readyRoomId)}`;
  fsMock.seed(`watch_party_rooms/${readyRoomId}`, {
    roomCode: 'RLS234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  fsMock.seed(readyTaskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: readyRoomId,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    leaseOwner: null,
    leaseExpiresAtMs: 0,
    nextAttemptAtMs: 0,
    eligibleAtMs: NOW_MS - 5000,
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${readyRoomId}`, {
    meta: { status: 'CLOSING', hostId: 'host_uid' },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks({ limit: 20 });
  assert.equal(summary.processed, 1);
  assert.equal(summary.succeeded, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${readyRoomId}`).status, 'CLOSED');
  assert.equal(fsMock.docs.has(readyTaskPath), false);
});

test('deleted/completed task can NEVER be resurrected by an older failing worker', async () => {
  const fsMock = createMockFirestore();
  const { logger } = createMockLogger();
  const roomId = 'room_no_resurrect';
  const taskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`;

  fsMock.seed(`watch_party_rooms/${roomId}`, {
    roomCode: 'NRS234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  fsMock.seed(taskPath, {
    taskType: 'CLOSE_ROOM',
    roomId,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    leaseOwner: null,
    leaseExpiresAtMs: 0,
    nextAttemptAtMs: 0,
    eligibleAtMs: 0,
  });

  // While Worker A is talking to RTDB, another worker completes & deletes the task; then Worker A's RTDB call fails!
  const rtdbMock = createMockRtdb({
    failOnTransaction: true,
    onBeforeTransaction: async () => {
      fsMock.docs.delete(taskPath);
      fsMock.seed(`watch_party_rooms/${roomId}`, {
        roomCode: 'NRS234',
        hostId: 'host_uid',
        status: 'CLOSED',
        participantCount: 0,
      });
    },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks({ workerId: 'stale_worker_A' });
  assert.equal(summary.failed, 1);
  assert.equal(summary.skippedLeaseLost, 1);
  // CRITICAL: Deleted task MUST stay deleted (NEVER recreated via set!)
  assert.equal(fsMock.docs.has(taskPath), false);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'CLOSED');
});

test('older worker with stale taskGeneration CANNOT delete or overwrite a newer generation leave task or newer membership', async () => {
  const fsMock = createMockFirestore();
  const { logger } = createMockLogger();
  const roomId = 'room_gen_fence';
  const uid = 'member_uid';
  const taskPath = `watch_party_cleanup_tasks/${buildLeaveCleanupTaskId(roomId, uid)}`;

  fsMock.seed(`watch_party_rooms/${roomId}`, {
    roomCode: 'GNF234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 1,
    membershipSeq: 2,
    cleanupGenerationSeq: 1,
    rtdbCleanupPending: { [uid]: 2 },
  });
  fsMock.seed(taskPath, {
    taskType: 'REVOKE_MEMBER',
    roomId,
    uid,
    targetVersion: 2,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    leaseOwner: null,
    leaseExpiresAtMs: 0,
    nextAttemptAtMs: 0,
    eligibleAtMs: 0,
  });

  // Mid-flight during Worker A (gen=1, targetVersion=2), user rejoins (v=3) and leaves again (v=3, gen=2)!
  const rtdbMock = createMockRtdb({
    onBeforeTransaction: async () => {
      // Newer rejoin (v=3) already wrote memberVersions[uid]=3 in RTDB, and a newer leave (gen=2) replaced the task!
      rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}/meta/memberVersions/${uid}`, 3);
      rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}/members/${uid}`, true);
      fsMock.seed(`watch_party_rooms/${roomId}`, {
        roomCode: 'GNF234',
        hostId: 'host_uid',
        status: 'ACTIVE',
        participantCount: 1,
        membershipSeq: 3,
        cleanupGenerationSeq: 2,
        rtdbCleanupPending: { [uid]: 3 },
      });
      fsMock.seed(taskPath, {
        taskType: 'REVOKE_MEMBER',
        roomId,
        uid,
        targetVersion: 3,
        status: 'PENDING',
        taskGeneration: 2,
        attempts: 1,
        leaseOwner: 'newer_inline_worker',
        leaseExpiresAtMs: NOW_MS + 30_000,
        nextAttemptAtMs: 0,
        eligibleAtMs: NOW_MS + 30_000,
      });
    },
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}`, {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { host_uid: 1, [uid]: 2 } },
    members: { host_uid: true, [uid]: true },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks({ workerId: 'old_worker_gen1' });
  assert.equal(summary.skippedLeaseLost, 1);
  assert.equal(summary.succeeded, 0);

  // Newer generation task (gen=2, targetVersion=3) MUST remain intact!
  const preservedTask = fsMock.docs.get(taskPath);
  assert.ok(preservedTask, 'Newer generation task must NOT be deleted by old worker');
  assert.equal(preservedTask.taskGeneration, 2);
  assert.equal(preservedTask.targetVersion, 3);
  assert.equal(preservedTask.leaseOwner, 'newer_inline_worker');
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).rtdbCleanupPending[uid], 3);
  // Newer RTDB membership (v=3) was NOT revoked by old gen=1 worker
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${roomId}/members/${uid}`), true);
});

test('worker whose lease expired mid-execution CANNOT finalize or delete the task', async () => {
  const fsMock = createMockFirestore();
  const { logger } = createMockLogger();
  let currentNowMs = NOW_MS;
  const roomId = 'room_expired_lease';
  const taskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`;

  fsMock.seed(`watch_party_rooms/${roomId}`, {
    roomCode: 'EXP234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  fsMock.seed(taskPath, {
    taskType: 'CLOSE_ROOM',
    roomId,
    status: 'PENDING',
    taskGeneration: 1,
    attempts: 0,
    leaseOwner: null,
    leaseExpiresAtMs: 0,
    nextAttemptAtMs: 0,
    eligibleAtMs: 0,
  });

  // Simulate Worker A stalling for 120s (> 90s lease TTL) before reaching finalize!
  let stalledOnce = false;
  const rtdbMock = createMockRtdb({
    onBeforeTransaction: async () => {
      if (!stalledOnce) {
        stalledOnce = true;
        currentNowMs += 120_000;
      }
    },
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${roomId}`, {
    meta: { status: 'CLOSING', hostId: 'host_uid' },
    playbackState: { commandSequence: 1 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => currentNowMs,
  });

  const summary = await handlers.processPendingCleanupTasks({ workerId: 'slow_worker_A' });
  assert.equal(summary.claimed, 1);
  assert.equal(summary.succeeded, 0);
  assert.equal(summary.skippedLeaseLost, 1);
  // Expired worker MUST NOT have finalized Firestore or deleted the task!
  assert.equal(fsMock.docs.has(taskPath), true);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'CLOSING');

  // Fresh Worker B runs after lease expiry, reclaims cleanly, and finishes idempotently
  const recovery = await handlers.processPendingCleanupTasks({ workerId: 'fresh_worker_B' });
  assert.equal(recovery.claimed, 1);
  assert.equal(recovery.succeeded, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${roomId}`).status, 'CLOSED');
  assert.equal(fsMock.docs.has(taskPath), false);
});

test('admin-only reprocessDeadLetterCleanupTask safely reprocesses valid CLOSING task and refuses ACTIVE rooms or newer memberships', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  // Case 1: Legitimate DEAD_LETTER task for a CLOSING room after RTDB recovers
  const validRoomId = 'room_dl_valid';
  const validTaskId = buildCloseCleanupTaskId(validRoomId);
  fsMock.seed(`watch_party_rooms/${validRoomId}`, {
    roomCode: 'DLV234',
    hostId: 'host_uid',
    status: 'CLOSING',
    cleanupGenerationSeq: 3,
    participantCount: 1,
  });
  fsMock.seed(`watch_party_cleanup_tasks/${validTaskId}`, {
    taskType: 'CLOSE_ROOM',
    roomId: validRoomId,
    status: 'DEAD_LETTER',
    taskGeneration: 3,
    attempts: 12,
    eligibleAtMs: null,
    lastError: 'RTDB_OUTAGE',
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${validRoomId}`, {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true },
    playbackState: { commandSequence: 1 },
  });

  // Case 2: DEAD_LETTER CLOSE_ROOM whose room is ACTIVE -> MUST refuse & retire task
  const activeRoomId = 'room_dl_active';
  const activeTaskId = buildCloseCleanupTaskId(activeRoomId);
  fsMock.seed(`watch_party_rooms/${activeRoomId}`, {
    roomCode: 'DLA234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
  });
  fsMock.seed(`watch_party_cleanup_tasks/${activeTaskId}`, {
    taskType: 'CLOSE_ROOM',
    roomId: activeRoomId,
    status: 'DEAD_LETTER',
    taskGeneration: 2,
    attempts: 12,
    eligibleAtMs: null,
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${activeRoomId}`, {
    meta: { status: 'ACTIVE', hostId: 'host_uid' },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 2 },
  });

  // Case 3: DEAD_LETTER REVOKE_MEMBER (targetVersion=2) where member rejoined with v=6 -> MUST refuse
  const memberRoomId = 'room_dl_member';
  const memberTaskId = buildLeaveCleanupTaskId(memberRoomId, 'member_uid');
  fsMock.seed(`watch_party_rooms/${memberRoomId}`, {
    roomCode: 'DLM234',
    hostId: 'host_uid',
    status: 'ACTIVE',
    participantCount: 2,
    membershipSeq: 6,
    rtdbCleanupPending: { member_uid: 2 },
  });
  fsMock.seed(`watch_party_rooms/${memberRoomId}/participants/member_uid`, {
    role: 'MEMBER',
    membershipVersion: 6,
  });
  fsMock.seed(`watch_party_cleanup_tasks/${memberTaskId}`, {
    taskType: 'REVOKE_MEMBER',
    roomId: memberRoomId,
    uid: 'member_uid',
    targetVersion: 2,
    status: 'DEAD_LETTER',
    taskGeneration: 2,
    attempts: 12,
    eligibleAtMs: null,
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${memberRoomId}`, {
    meta: { status: 'ACTIVE', hostId: 'host_uid', memberVersions: { member_uid: 6 } },
    members: { host_uid: true, member_uid: true },
    playbackState: { commandSequence: 2 },
  });

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // Verify reprocessDeadLetterCleanupTask is NOT exported as a public HTTP endpoint in index.js
  const indexExports = require('./index.js');
  assert.equal(indexExports.reprocessDeadLetterCleanupTask, undefined);

  // Rejects missing operatorId
  await assert.rejects(
    () => handlers.reprocessDeadLetterCleanupTask({ taskId: validTaskId, operatorId: '' }),
    /INVALID_OPERATOR_ID/,
  );

  // Case 1 succeeds immediately with bumped generation
  const res1 = await handlers.reprocessDeadLetterCleanupTask({
    taskId: validTaskId,
    operatorId: 'ops_admin_1',
    executeImmediately: true,
  });
  assert.equal(res1.outcome, 'REARMED');
  assert.equal(res1.taskGeneration, 4);
  assert.equal(res1.executionSummary.succeeded, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${validRoomId}`).status, 'CLOSED');
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${validRoomId}`), undefined);
  assert.equal(fsMock.docs.has(`watch_party_cleanup_tasks/${validTaskId}`), false);

  // Case 2 refuses ACTIVE room & leaves room + RTDB intact
  const res2 = await handlers.reprocessDeadLetterCleanupTask({
    taskId: activeTaskId,
    operatorId: 'ops_admin_1',
    executeImmediately: true,
  });
  assert.equal(res2.outcome, 'SKIPPED_ACTIVE_ROOM');
  assert.equal(res2.rearmed, false);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${activeRoomId}`).status, 'ACTIVE');
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${activeRoomId}/members/host_uid`), true);
  assert.equal(fsMock.docs.has(`watch_party_cleanup_tasks/${activeTaskId}`), false);

  // Case 3 refuses superseded member & leaves v=6 membership intact
  const res3 = await handlers.reprocessDeadLetterCleanupTask({
    taskId: memberTaskId,
    operatorId: 'ops_admin_1',
    executeImmediately: true,
  });
  assert.equal(res3.outcome, 'SKIPPED_SUPERSEDED_MEMBER');
  assert.equal(res3.rearmed, false);
  assert.equal(
    fsMock.docs.get(`watch_party_rooms/${memberRoomId}/participants/member_uid`).membershipVersion,
    6,
  );
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${memberRoomId}/members/member_uid`), true);
  assert.equal(fsMock.docs.has(`watch_party_cleanup_tasks/${memberTaskId}`), false);
});

test('backfillLegacyCleanupTasks safely upgrades missing eligibleAtMs/taskGeneration and dead-letters missing/invalid required fields', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger, logs } = createMockLogger();

  // Legacy valid task missing eligibleAtMs and taskGeneration
  const legacyRoomId = 'room_legacy_bf';
  const legacyTaskPath = `watch_party_cleanup_tasks/${buildCloseCleanupTaskId(legacyRoomId)}`;
  fsMock.seed(`watch_party_rooms/${legacyRoomId}`, {
    roomCode: 'LGC234',
    hostId: 'host_uid',
    status: 'CLOSING',
    participantCount: 1,
  });
  fsMock.seed(legacyTaskPath, {
    taskType: 'CLOSE_ROOM',
    roomId: legacyRoomId,
    status: 'PENDING',
    attempts: 1,
    nextAttemptAtMs: NOW_MS - 10_000,
  });
  rtdbMock.setAt(`watch_party_rtdb/rooms/${legacyRoomId}`, {
    meta: { status: 'CLOSING', hostId: 'host_uid' },
    playbackState: { commandSequence: 1 },
  });

  // Invalid REVOKE_MEMBER missing required targetVersion field
  const missingVersionTaskPath = 'watch_party_cleanup_tasks/legacy_missing_version';
  fsMock.seed(missingVersionTaskPath, {
    taskType: 'REVOKE_MEMBER',
    roomId: 'room_legacy_bf',
    uid: 'member_uid',
    status: 'PENDING',
    attempts: 0,
  });

  assert.equal(isValidCleanupTaskPayload({ taskType: 'REVOKE_MEMBER', roomId: 'r1', uid: 'u1' }), false);
  assert.equal(
    isValidCleanupTaskPayload({ taskType: 'REVOKE_MEMBER', roomId: 'r1', uid: 'u1', targetVersion: -1 }),
    false,
  );
  assert.equal(
    isValidCleanupTaskPayload({ taskType: 'REVOKE_MEMBER', roomId: 'r1', uid: 'u1', targetVersion: 0 }),
    true,
  );

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  // Before backfill, legacy doc without eligibleAtMs is skipped by composite range query
  const beforeRun = await handlers.processPendingCleanupTasks();
  assert.equal(beforeRun.processed, 0);

  // Bounded backfill upgrades valid legacy task and dead-letters missing-targetVersion task
  const bfResult = await handlers.backfillLegacyCleanupTasks({ limit: 500 });
  assert.equal(bfResult.scanned, 2);
  assert.equal(bfResult.backfilled, 1);
  assert.equal(bfResult.deadLettered, 1);

  const upgraded = fsMock.docs.get(legacyTaskPath);
  assert.equal(upgraded.eligibleAtMs, NOW_MS - 10_000);
  assert.equal(upgraded.taskGeneration, 1);
  assert.equal(fsMock.docs.get(missingVersionTaskPath).status, 'DEAD_LETTER');
  assert.equal(
    logs.error.some(
      (e) =>
        e.msg === 'WATCH_PARTY_CLEANUP_DEAD_LETTER' &&
        e.meta.taskId === 'legacy_missing_version' &&
        e.meta.reason === 'INVALID_TASK_PAYLOAD',
    ),
    true,
  );

  // After backfill, processPendingCleanupTasks picks up and completes the legacy task cleanly!
  const afterRun = await handlers.processPendingCleanupTasks();
  assert.equal(afterRun.processed, 1);
  assert.equal(afterRun.succeeded, 1);
  assert.equal(fsMock.docs.get(`watch_party_rooms/${legacyRoomId}`).status, 'CLOSED');
  assert.equal(rtdbMock.getAt(`watch_party_rtdb/rooms/${legacyRoomId}`), undefined);
});

test('bounded query and retry cost holds when 25 tasks are in backoff and 0 tasks are ready', async () => {
  const fsMock = createMockFirestore();
  const rtdbMock = createMockRtdb();
  const { logger } = createMockLogger();

  for (let i = 1; i <= 25; i += 1) {
    const roomId = `room_cost_${i}`;
    fsMock.seed(`watch_party_cleanup_tasks/${buildCloseCleanupTaskId(roomId)}`, {
      taskType: 'CLOSE_ROOM',
      roomId,
      status: 'PENDING',
      taskGeneration: 1,
      attempts: 4,
      leaseOwner: null,
      leaseExpiresAtMs: 0,
      nextAttemptAtMs: NOW_MS + 240_000,
      eligibleAtMs: NOW_MS + 240_000,
    });
  }
  fsMock.resetWriteCount();
  rtdbMock.resetMutationCount();

  const handlers = createWatchPartyHandlers({
    admin: createMockAdmin({}),
    db: fsMock.db,
    fieldValue: MOCK_FIELD_VALUE,
    getRtdbOverride: () => rtdbMock.rtdb,
    loggerOverride: logger,
    clockMs: () => NOW_MS,
  });

  const summary = await handlers.processPendingCleanupTasks();
  assert.equal(summary.processed, 0);
  assert.equal(summary.claimed, 0);
  assert.equal(fsMock.getQueryCount(), 1);
  assert.equal(fsMock.getWriteCount(), 0);
  assert.equal(rtdbMock.getMutationCount(), 0);
});



