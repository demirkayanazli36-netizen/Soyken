'use strict';

const crypto = require('node:crypto');

const WATCH_PARTY_RTDB_URL =
  process.env.WATCH_PARTY_RTDB_URL ||
  'https://gen-lang-client-0649889808-default-rtdb.firebaseio.com';

const WATCH_PARTY_CONFIG = Object.freeze({
  MAX_PARTICIPANTS: 10,
  ROOM_CODE_LENGTH: 6,
  ROOM_CODE_ALPHABET: 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789',
  MAX_CODE_GENERATION_ATTEMPTS: 8,
  MAX_MESSAGE_LENGTH: 300,
  MAX_DISPLAY_NAME_LENGTH: 40,
  MIN_MESSAGE_INTERVAL_MS: 1200,
  MAX_MESSAGES_PER_MINUTE: 20,
  MAX_CREATE_ROOMS_PER_5MIN: 5,
  MAX_JOIN_FAILURES_PER_5MIN: 5,
  JOIN_LOCKOUT_MS: 60 * 1000,
  MAX_COMMANDS_PER_15SEC: 30,
  MAX_SYNC_EVENTS_RETAINED: 50,
  COLLECTION_ROOMS: 'watch_party_rooms',
  COLLECTION_ROOM_CODES: 'watch_party_room_codes',
  COLLECTION_RATE_LIMITS: 'watch_party_rate_limits',
  COLLECTION_CLEANUP_TASKS: 'watch_party_cleanup_tasks',
  SUBCOLLECTION_PARTICIPANTS: 'participants',
  SUBCOLLECTION_MESSAGES: 'messages',
  RTDB_ROOT: 'watch_party_rtdb',
  RTDB_ROOMS: 'rooms',
  SUBSCRIPTION_PRODUCT_ID: 'soyken_premium',
  CLEANUP_SCHEDULE: 'every 5 minutes',
  CLEANUP_BATCH_LIMIT: 20,
  CLEANUP_MAX_BATCH_LIMIT: 25,
  CLEANUP_MAX_ATTEMPTS: 12,
  CLEANUP_LEASE_TTL_MS: 90 * 1000,
  CLEANUP_INLINE_LEASE_TTL_MS: 30 * 1000,
  CLEANUP_BASE_BACKOFF_MS: 30 * 1000,
  CLEANUP_MAX_BACKOFF_MS: 60 * 60 * 1000,
});

const ALLOWED_CONTENT_TYPES = new Set(['LIVE_TV', 'VOD']);
const ALLOWED_ACTIONS = new Set([
  'PLAY',
  'PAUSE',
  'SEEK',
  'RESUME',
  'CONTENT_CHANGE',
]);
const ALLOWED_BASE_PLANS = new Set(['monthly', 'yearly']);
const ENTITLED_SUBSCRIPTION_STATES = new Set([
  'SUBSCRIPTION_STATE_ACTIVE',
  'SUBSCRIPTION_STATE_IN_GRACE_PERIOD',
  'SUBSCRIPTION_STATE_CANCELED',
]);
const FORBIDDEN_URL_REGEX = /https?:\/\/|rtsp:\/\/|rtmp:\/\//i;
const SAFE_ID_REGEX = /^[A-Za-z0-9_-]{1,128}$/;
const VALID_ROOM_CODE_REGEX = /^[A-Z0-9]{6}$/;

/**
 * Computes capped exponential backoff in milliseconds for a failed cleanup task attempt.
 * Attempt 1 -> 30s, Attempt 2 -> 60s, Attempt 3 -> 2m, ..., capped at 60m.
 */
function computeCleanupBackoffMs(attempts) {
  const safeAttempts = Math.max(1, Math.floor(Number(attempts) || 1));
  const multiplier = Math.pow(2, Math.min(safeAttempts - 1, 10));
  return Math.min(
    WATCH_PARTY_CONFIG.CLEANUP_BASE_BACKOFF_MS * multiplier,
    WATCH_PARTY_CONFIG.CLEANUP_MAX_BACKOFF_MS,
  );
}

/**
 * Computes the single canonical eligibility timestamp used by the starvation-free
 * Firestore composite index (`status ASC, eligibleAtMs ASC`).
 * A task is eligible for pickup strictly when `eligibleAtMs <= nowMs`, meaning BOTH
 * its exponential backoff (`nextAttemptAtMs`) AND any active worker lease (`leaseExpiresAtMs`)
 * have elapsed.
 */
function computeEligibleAtMs(nextAttemptAtMs, leaseExpiresAtMs) {
  const next = Number.isFinite(Number(nextAttemptAtMs)) ? Math.max(0, Number(nextAttemptAtMs)) : 0;
  const lease = Number.isFinite(Number(leaseExpiresAtMs))
    ? Math.max(0, Number(leaseExpiresAtMs))
    : 0;
  return Math.max(next, lease);
}

/**
 * Collision-free deterministic document ID for CLOSE_ROOM cleanup tasks.
 * Uses domain-separated SHA-256 so arbitrary safe roomIds (up to 128 chars) always produce
 * a fixed-length 46-char Firestore ID that can never collide with leave tasks.
 */
function buildCloseCleanupTaskId(roomId) {
  const digest = crypto
    .createHash('sha256')
    .update(`CLOSE_ROOM\0${String(roomId || '')}`)
    .digest('hex')
    .slice(0, 40);
  return `close_${digest}`;
}

/**
 * Collision-free deterministic document ID for REVOKE_MEMBER cleanup tasks.
 * Uses null-byte delimited SHA-256 over (roomId, uid) so underscore-containing IDs such as
 * ("a_b", "c") vs ("a", "b_c") can NEVER collide and length stays fixed at 46 chars.
 */
function buildLeaveCleanupTaskId(roomId, uid) {
  const digest = crypto
    .createHash('sha256')
    .update(`REVOKE_MEMBER\0${String(roomId || '')}\0${String(uid || '')}`)
    .digest('hex')
    .slice(0, 40);
  return `leave_${digest}`;
}

/**
 * Validates required structural fields of a persisted cleanup task document.
 */
function isValidCleanupTaskPayload(task) {
  if (!task || typeof task !== 'object') return false;
  if (task.taskType === 'CLOSE_ROOM') {
    return isValidSafeId(task.roomId);
  }
  if (task.taskType === 'REVOKE_MEMBER') {
    if (!isValidSafeId(task.roomId) || !isValidSafeId(task.uid)) return false;
    if (task.targetVersion === undefined || task.targetVersion === null) return false;
    const version = Number(task.targetVersion);
    return Number.isInteger(version) && version >= 0;
  }
  return false;
}

function generateRoomCode() {
  const alphabet = WATCH_PARTY_CONFIG.ROOM_CODE_ALPHABET;
  let code = '';
  for (let i = 0; i < WATCH_PARTY_CONFIG.ROOM_CODE_LENGTH; i += 1) {
    code += alphabet[crypto.randomInt(0, alphabet.length)];
  }
  return code;
}

function normalizeRoomCode(raw) {
  if (typeof raw !== 'string') return '';
  return raw.replace(/[\s-]+/g, '').trim().toUpperCase();
}

function isValidRoomCode(code) {
  return typeof code === 'string' && VALID_ROOM_CODE_REGEX.test(code);
}

function isValidSafeId(id) {
  return typeof id === 'string' && SAFE_ID_REGEX.test(id);
}

function clampPlaybackSpeed(speed) {
  const num = Number(speed);
  if (!Number.isFinite(num) || num <= 0) return 1.0;
  return Math.min(2.0, Math.max(0.5, Math.round(num * 100) / 100));
}

function clampNonNegativeInt(value, fallback = 0) {
  const num = Number(value);
  if (!Number.isFinite(num) || num < 0) return fallback;
  return Math.floor(num);
}

function sanitizeDisplayName(rawName, decodedToken) {
  const candidate =
    (typeof rawName === 'string' && rawName.trim()) ||
    (typeof decodedToken?.name === 'string' && decodedToken.name.trim()) ||
    (typeof decodedToken?.email === 'string' && decodedToken.email.split('@')[0]) ||
    'İzleyici';
  return (
    candidate
      .replace(/[\u0000-\u001F\u007F]/g, '')
      .trim()
      .slice(0, WATCH_PARTY_CONFIG.MAX_DISPLAY_NAME_LENGTH) || 'İzleyici'
  );
}

/**
 * Pure server-side evaluator for Soyken Premium entitlement documents written by
 * `verifyPlaySubscription` and `playRtdnWebhook` at `users/{uid}/entitlements/premium`.
 *
 * Security invariants:
 * - Requires `active === true`, `productId === 'soyken_premium'`, an entitled V2 state
 *   (`ACTIVE`, `IN_GRACE_PERIOD`, or unexpired `CANCELED`), valid basePlanId (`monthly`/`yearly`),
 *   and a strictly future `expiryTimeMillis > nowMs`.
 * - Missing, false, expired, or unrecognized product/plan records are denied.
 */
function evaluatePremiumEntitlement(entitlementData, nowMs = Date.now()) {
  if (!entitlementData || typeof entitlementData !== 'object') {
    return { entitled: false, reason: 'ENTITLEMENT_MISSING' };
  }
  if (entitlementData.active !== true) {
    return { entitled: false, reason: 'ENTITLEMENT_INACTIVE' };
  }
  if (entitlementData.productId !== WATCH_PARTY_CONFIG.SUBSCRIPTION_PRODUCT_ID) {
    return { entitled: false, reason: 'PRODUCT_MISMATCH' };
  }
  const basePlanId =
    typeof entitlementData.basePlanId === 'string' ? entitlementData.basePlanId.trim() : '';
  if (!ALLOWED_BASE_PLANS.has(basePlanId)) {
    return { entitled: false, reason: 'INVALID_BASE_PLAN' };
  }
  const subscriptionState =
    typeof entitlementData.subscriptionState === 'string'
      ? entitlementData.subscriptionState.trim()
      : '';
  if (!ENTITLED_SUBSCRIPTION_STATES.has(subscriptionState)) {
    return { entitled: false, reason: 'STATE_NOT_ENTITLED' };
  }
  const expiryTimeMillis = Number(entitlementData.expiryTimeMillis || 0);
  if (!Number.isFinite(expiryTimeMillis) || expiryTimeMillis <= nowMs) {
    return { entitled: false, reason: 'ENTITLEMENT_EXPIRED' };
  }
  return {
    entitled: true,
    reason: 'ACTIVE_PREMIUM',
    basePlanId,
    subscriptionState,
    expiryTimeMillis,
  };
}

/**
 * Retains only the newest `maxRetained` synchronization events ordered by `commandSequence`.
 * Executed atomically inside RTDB playback transactions so pruning is never fire-and-forget
 * and never writes into a concurrently closed room.
 */
function pruneSyncEventsMap(eventsMap, maxRetained = WATCH_PARTY_CONFIG.MAX_SYNC_EVENTS_RETAINED) {
  if (!eventsMap || typeof eventsMap !== 'object') {
    return {};
  }
  const entries = Object.entries(eventsMap);
  if (entries.length <= maxRetained) {
    return { ...eventsMap };
  }
  entries.sort((a, b) => {
    const seqA = Number(a[1]?.commandSequence || 0);
    const seqB = Number(b[1]?.commandSequence || 0);
    if (seqA !== seqB) return seqA - seqB;
    return a[0].localeCompare(b[0]);
  });
  const kept = entries.slice(entries.length - maxRetained);
  const pruned = {};
  for (const [key, value] of kept) {
    pruned[key] = value;
  }
  return pruned;
}

/**
 * Strictly extracts ONLY safe content matching metadata.
 * NEVER accepts or persists streamUrl, M3U URLs, credentials, headers, or tokens.
 */
function sanitizeContentPayload(body) {
  if (!body || typeof body !== 'object') {
    return { ok: false, error: 'INVALID_CONTENT', message: 'İçerik bilgisi eksik.' };
  }

  const contentId = typeof body.contentId === 'string' ? body.contentId.trim() : '';
  const contentTypeRaw =
    typeof body.contentType === 'string' ? body.contentType.trim().toUpperCase() : 'LIVE_TV';
  const contentType = ALLOWED_CONTENT_TYPES.has(contentTypeRaw) ? contentTypeRaw : 'LIVE_TV';
  const contentTitle =
    typeof body.contentTitle === 'string'
      ? body.contentTitle.replace(/[\u0000-\u001F\u007F]/g, '').trim().slice(0, 120)
      : '';
  const normalizedTitle =
    typeof body.normalizedTitle === 'string'
      ? body.normalizedTitle.replace(/[\u0000-\u001F\u007F]/g, '').trim().slice(0, 120)
      : contentTitle.toLowerCase();
  const tvgId =
    typeof body.tvgId === 'string'
      ? body.tvgId.replace(/[\u0000-\u001F\u007F]/g, '').trim().slice(0, 96)
      : '';
  const categoryHint =
    typeof body.categoryHint === 'string'
      ? body.categoryHint.replace(/[\u0000-\u001F\u007F]/g, '').trim().slice(0, 80)
      : '';

  if (!contentId || contentId.length > 128) {
    return { ok: false, error: 'INVALID_CONTENT', message: 'Geçerli bir içerik kimliği gerekli.' };
  }

  // Block any attempt to smuggle stream URLs inside metadata strings
  const fieldsToInspect = [contentId, contentTitle, normalizedTitle, tvgId, categoryHint];
  if (fieldsToInspect.some((val) => FORBIDDEN_URL_REGEX.test(val))) {
    return {
      ok: false,
      error: 'FORBIDDEN_STREAM_URL',
      message: 'Yayın bağlantısı oda verilerine kaydedilemez.',
    };
  }

  return {
    ok: true,
    content: {
      contentId,
      contentType,
      contentTitle,
      normalizedTitle,
      tvgId,
      categoryHint,
    },
  };
}

function sanitizeChatMessage(rawText) {
  if (typeof rawText !== 'string') {
    return { ok: false, message: 'Mesaj metni geçersiz.' };
  }
  const cleaned = rawText
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .replace(/[\u0000-\u0009\u000B-\u001F\u007F]/g, '')
    .replace(/\n{3,}/g, '\n\n')
    .trim();

  if (!cleaned) {
    return { ok: false, message: 'Boş mesaj gönderilemez.' };
  }
  if (cleaned.length > WATCH_PARTY_CONFIG.MAX_MESSAGE_LENGTH) {
    return {
      ok: false,
      message: `Mesaj en fazla ${WATCH_PARTY_CONFIG.MAX_MESSAGE_LENGTH} karakter olabilir.`,
    };
  }
  return { ok: true, text: cleaned };
}

/**
 * Pure sliding-window / lockout evaluation helper (unit-testable without Firestore).
 */
function evaluateRateLimitWindow({
  existing,
  nowMs,
  windowMs,
  maxRequests,
  minIntervalMs = 0,
  lockoutMs = 0,
}) {
  const prev = existing && typeof existing === 'object' ? existing : {};
  const lockedUntilMs = Number(prev.lockedUntilMs || 0);
  if (lockedUntilMs > nowMs) {
    return {
      allowed: false,
      locked: true,
      retryAfterMs: lockedUntilMs - nowMs,
      nextState: prev,
    };
  }

  const lastAtMs = Number(prev.lastAtMs || 0);
  if (minIntervalMs > 0 && lastAtMs > 0 && nowMs - lastAtMs < minIntervalMs) {
    return {
      allowed: false,
      locked: false,
      retryAfterMs: minIntervalMs - (nowMs - lastAtMs),
      nextState: prev,
    };
  }

  const windowStartMs = Number(prev.windowStartMs || 0);
  const inWindow = windowStartMs > 0 && nowMs - windowStartMs < windowMs;
  const currentCount = inWindow ? Number(prev.count || 0) : 0;

  if (currentCount >= maxRequests) {
    const newLockedUntil = lockoutMs > 0 ? nowMs + lockoutMs : windowStartMs + windowMs;
    return {
      allowed: false,
      locked: lockoutMs > 0,
      retryAfterMs: Math.max(1000, newLockedUntil - nowMs),
      nextState: {
        windowStartMs: inWindow ? windowStartMs : nowMs,
        count: currentCount,
        lastAtMs: nowMs,
        lockedUntilMs: newLockedUntil,
      },
    };
  }

  return {
    allowed: true,
    locked: false,
    retryAfterMs: 0,
    nextState: {
      windowStartMs: inWindow ? windowStartMs : nowMs,
      count: currentCount + 1,
      lastAtMs: nowMs,
      lockedUntilMs: 0,
    },
  };
}

function createWatchPartyHandlers({
  admin,
  db,
  rtdbUrl = WATCH_PARTY_RTDB_URL,
  fieldValue = null,
  getRtdbOverride = null,
  loggerOverride = null,
  clockMs = () => Date.now(),
}) {
  const FieldValue = fieldValue || require('firebase-admin/firestore').FieldValue;
  const logger = loggerOverride || require('firebase-functions/logger');

  function getRtdb() {
    if (typeof getRtdbOverride === 'function') {
      return getRtdbOverride();
    }
    if (!rtdbUrl || !rtdbUrl.startsWith('https://')) {
      return null;
    }
    const { getDatabase } = require('firebase-admin/database');
    return getDatabase(admin.app(), rtdbUrl);
  }

  function rtdbRoomRef(rtdb, roomId) {
    return rtdb
      .ref(WATCH_PARTY_CONFIG.RTDB_ROOT)
      .child(WATCH_PARTY_CONFIG.RTDB_ROOMS)
      .child(roomId);
  }

  /**
   * Authoritative server-side Premium check against `users/{uid}/entitlements/premium`.
   * Distinguishes Firestore read errors (`503 ENTITLEMENT_CHECK_FAILED`) from genuine
   * non-Premium users (`403 PREMIUM_REQUIRED`) so transient backend errors never falsely
   * tell Premium subscribers they lack a subscription.
   */
  async function requireActivePremium(uid, res, actionLabel) {
    let entitlementSnap;
    try {
      entitlementSnap = await db
        .collection('users')
        .doc(uid)
        .collection('entitlements')
        .doc('premium')
        .get();
    } catch (readErr) {
      logger.error('WatchParty failed to read Premium entitlement from Firestore', {
        uid,
        action: actionLabel,
        message: readErr?.message || String(readErr),
      });
      res.status(503).json({
        error: 'ENTITLEMENT_CHECK_FAILED',
        message: 'Abonelik durumunuz şu anda doğrulanamadı. Lütfen birkaç saniye sonra tekrar deneyin.',
      });
      return null;
    }

    const evaluation = evaluatePremiumEntitlement(
      entitlementSnap.exists ? entitlementSnap.data() : null,
      clockMs(),
    );
    if (!evaluation.entitled) {
      logger.info('WatchParty denied action due to missing/inactive Premium entitlement', {
        uid,
        action: actionLabel,
        reason: evaluation.reason,
      });
      res.status(403).json({
        error: 'PREMIUM_REQUIRED',
        reason: evaluation.reason,
        message:
          'Birlikte İzle odası oluşturmak ve oynatmayı yönetmek için aktif Soyken Premium aboneliği gereklidir.',
      });
      return null;
    }

    return evaluation;
  }

  async function verifyRequestAuthAndAppCheck(req, res) {
    if (req.method !== 'POST') {
      res.status(405).json({ error: 'METHOD_NOT_ALLOWED' });
      return null;
    }

    // Layer 1: Firebase App Check verification (aligned with verifyPlaySubscription)
    const appCheckToken = (req.get('X-Firebase-AppCheck') || '').trim();
    const enforceAppCheck = process.env.ENFORCE_APP_CHECK === 'true';

    if (appCheckToken) {
      try {
        await admin.appCheck().verifyToken(appCheckToken);
      } catch (appCheckErr) {
        logger.warn('WatchParty rejected invalid App Check token', {
          code: appCheckErr?.code || 'unknown',
        });
        res.status(401).json({
          error: 'INVALID_APP_CHECK_TOKEN',
          message: 'Uygulama güvenlik doğrulaması (App Check) başarısız oldu. Lütfen tekrar deneyin.',
        });
        return null;
      }
    } else if (enforceAppCheck) {
      res.status(401).json({
        error: 'MISSING_APP_CHECK_TOKEN',
        message: 'Uygulama güvenlik doğrulaması eksik. Lütfen uygulamayı güncelleyin.',
      });
      return null;
    }

    // Layer 2: Firebase Auth ID token (strictly non-anonymous)
    const authHeader = req.get('Authorization') || '';
    if (!authHeader.startsWith('Bearer ')) {
      res.status(401).json({
        error: 'UNAUTHENTICATED',
        message: 'Birlikte İzle için Google hesabınızla giriş yapın.',
      });
      return null;
    }

    const idToken = authHeader.slice('Bearer '.length).trim();
    if (!idToken) {
      res.status(401).json({
        error: 'INVALID_AUTH_TOKEN',
        message: 'Oturum belirteci geçersiz.',
      });
      return null;
    }

    let decodedToken;
    try {
      decodedToken = await admin.auth().verifyIdToken(idToken, true);
    } catch (authErr) {
      logger.warn('WatchParty rejected invalid Auth token', {
        code: authErr?.code || 'unknown',
      });
      res.status(401).json({
        error: 'INVALID_AUTH_TOKEN',
        message: 'Oturum doğrulaması geçersiz. Lütfen Google hesabınızla yeniden giriş yapın.',
      });
      return null;
    }

    const signInProvider =
      typeof decodedToken?.firebase?.sign_in_provider === 'string'
        ? decodedToken.firebase.sign_in_provider.trim()
        : '';
    if (!signInProvider || signInProvider === 'anonymous') {
      res.status(401).json({
        error: 'UNAUTHENTICATED',
        message:
          'Anonim veya sağlayıcısı doğrulanmamış oturumlar Birlikte İzle için kullanılamaz. Google hesabınızla giriş yapın.',
      });
      return null;
    }

    return decodedToken;
  }

  async function enforceRateLimit(limitKey, options) {
    const ref = db.collection(WATCH_PARTY_CONFIG.COLLECTION_RATE_LIMITS).doc(limitKey);
    const nowMs = clockMs();
    return db.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      const result = evaluateRateLimitWindow({
        existing: snap.exists ? snap.data() : null,
        nowMs,
        ...options,
      });
      tx.set(
        ref,
        {
          ...result.nextState,
          updatedAt: FieldValue.serverTimestamp(),
        },
        { merge: true },
      );
      return result;
    });
  }

  async function checkJoinLockout(uid) {
    const ref = db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_RATE_LIMITS)
      .doc(`join_fail_${uid}`);
    const snap = await ref.get();
    if (!snap.exists) return { locked: false, retryAfterMs: 0 };
    const lockedUntilMs = Number(snap.data()?.lockedUntilMs || 0);
    const nowMs = clockMs();
    if (lockedUntilMs > nowMs) {
      return { locked: true, retryAfterMs: lockedUntilMs - nowMs };
    }
    return { locked: false, retryAfterMs: 0 };
  }

  async function recordJoinFailure(uid) {
    return enforceRateLimit(`join_fail_${uid}`, {
      windowMs: 5 * 60 * 1000,
      maxRequests: WATCH_PARTY_CONFIG.MAX_JOIN_FAILURES_PER_5MIN,
      lockoutMs: WATCH_PARTY_CONFIG.JOIN_LOCKOUT_MS,
    });
  }

  async function clearJoinFailures(uid) {
    const ref = db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_RATE_LIMITS)
      .doc(`join_fail_${uid}`);
    try {
      await ref.delete();
    } catch (err) {
      logger.warn('clearJoinFailures delete failed', {
        uid,
        message: err?.message || String(err),
      });
    }
  }

  function cleanupTaskRefForClose(roomId) {
    return db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
      .doc(buildCloseCleanupTaskId(roomId));
  }

  function cleanupTaskRefForLeave(roomId, uid) {
    return db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
      .doc(buildLeaveCleanupTaskId(roomId, uid));
  }

  function emitDeadLetterErrorLog({
    taskId,
    taskPath,
    taskType,
    roomId,
    uid = null,
    targetVersion = null,
    taskGeneration = null,
    attempts = 0,
    reason,
    lastError,
    deadLetteredAtMs,
  }) {
    logger.error('WATCH_PARTY_CLEANUP_DEAD_LETTER', {
      alertType: 'WATCH_PARTY_CLEANUP_DEAD_LETTER',
      severity: 'ERROR',
      taskId: taskId || null,
      taskPath: taskPath || null,
      taskType: taskType || null,
      roomId: roomId || null,
      uid: uid || null,
      targetVersion: targetVersion ?? null,
      taskGeneration: taskGeneration ?? null,
      attempts,
      maxAttempts: WATCH_PARTY_CONFIG.CLEANUP_MAX_ATTEMPTS,
      reason,
      lastError: typeof lastError === 'string' ? lastError.slice(0, 300) : null,
      deadLetteredAtMs,
    });
  }

  /**
   * Verifies that a cleanup task document still exists, is PENDING, matches the caller's
   * exact `taskGeneration` and `leaseOwner`, and has a non-expired lease (`leaseExpiresAtMs > nowMs`).
   * Prevents stale/expired workers from recreating deleted tasks, clobbering newer leases,
   * or deleting newer task generations.
   */
  function verifyTaskLeaseAndGeneration(taskSnap, { expectedLeaseOwner, expectedGeneration, nowMs }) {
    if (!taskSnap || !taskSnap.exists) {
      return { ok: false, reason: 'TASK_DELETED' };
    }
    const data = taskSnap.data() || {};
    if (data.status !== 'PENDING') {
      return { ok: false, reason: 'TASK_NOT_PENDING', data };
    }
    if (typeof expectedLeaseOwner !== 'string' || !expectedLeaseOwner.trim()) {
      return { ok: false, reason: 'MISSING_LEASE_OWNER', data };
    }
    const safeExpectedGen = Number(expectedGeneration);
    if (!Number.isInteger(safeExpectedGen) || safeExpectedGen <= 0) {
      return { ok: false, reason: 'MISSING_TASK_GENERATION', data };
    }
    if (Number(data.taskGeneration || 0) !== safeExpectedGen) {
      return { ok: false, reason: 'GENERATION_MISMATCH', data };
    }
    if (typeof data.leaseOwner !== 'string' || !data.leaseOwner || data.leaseOwner !== expectedLeaseOwner) {
      return { ok: false, reason: 'LEASE_OWNER_MISMATCH', data };
    }
    if (typeof data.leaseExpiresAtMs !== 'number' || data.leaseExpiresAtMs <= nowMs) {
      return { ok: false, reason: 'LEASE_EXPIRED', data };
    }
    return { ok: true, data };
  }

  async function recordCleanupTaskFailure(taskRef, err, context, extraFields = {}) {
    const errMessage = err?.message || String(err);
    const nowMs = clockMs();
    const expectedLeaseOwner =
      typeof extraFields.expectedLeaseOwner === 'string'
        ? extraFields.expectedLeaseOwner
        : null;
    const expectedGeneration = Number(extraFields.expectedGeneration || 0);
    const providedAttempts = Number(extraFields.attempts || 0);

    let updated = false;
    let skippedReason = null;
    let movedToDeadLetter = false;
    let finalAttempts = 0;
    let deadLetterPayload = null;

    try {
      await db.runTransaction(async (tx) => {
        const snap = await tx.get(taskRef);
        const check = verifyTaskLeaseAndGeneration(snap, {
          expectedLeaseOwner,
          expectedGeneration,
          nowMs,
        });
        if (!check.ok) {
          skippedReason = check.reason;
          return;
        }

        const existing = check.data;
        const attempts = Math.max(1, providedAttempts || Number(existing.attempts || 1));
        finalAttempts = attempts;
        const exhausted = attempts >= WATCH_PARTY_CONFIG.CLEANUP_MAX_ATTEMPTS;
        movedToDeadLetter = exhausted;
        const nextAttemptAtMs = exhausted ? null : nowMs + computeCleanupBackoffMs(attempts);

        // Strictly use tx.update (NEVER tx.set) so deleted tasks can NEVER be resurrected.
        tx.update(taskRef, {
          attempts,
          status: exhausted ? 'DEAD_LETTER' : 'PENDING',
          leaseOwner: null,
          leaseExpiresAtMs: 0,
          nextAttemptAtMs,
          eligibleAtMs: exhausted ? null : nextAttemptAtMs,
          deadLetteredAtMs: exhausted ? nowMs : existing.deadLetteredAtMs || null,
          lastError: errMessage.slice(0, 300),
          lastAttemptAtMs: nowMs,
          updatedAt: FieldValue.serverTimestamp(),
        });
        updated = true;

        if (exhausted) {
          deadLetterPayload = {
            taskId: taskRef.id,
            taskPath: taskRef.path,
            taskType: existing.taskType || null,
            roomId: existing.roomId || context?.roomId || null,
            uid: existing.uid || context?.uid || null,
            targetVersion: existing.targetVersion ?? null,
            taskGeneration: existing.taskGeneration ?? expectedGeneration,
            attempts,
            reason: 'MAX_ATTEMPTS_EXCEEDED',
            lastError: errMessage.slice(0, 300),
            deadLetteredAtMs: nowMs,
          };
        }
      });

      if (skippedReason) {
        logger.warn('recordCleanupTaskFailure skipped due to stale/missing task lease or generation', {
          ...context,
          taskPath: taskRef.path,
          skippedReason,
          expectedLeaseOwner,
          expectedGeneration,
        });
      }

      if (movedToDeadLetter && deadLetterPayload) {
        emitDeadLetterErrorLog(deadLetterPayload);
      }
    } catch (metaErr) {
      logger.error('WatchParty cleanup task failure metadata write failed', {
        ...context,
        taskPath: taskRef.path,
        originalError: errMessage,
        metadataError: metaErr?.message || String(metaErr),
      });
    }

    return { updated, skippedReason, movedToDeadLetter, attempts: finalAttempts };
  }

  /**
   * Atomically revokes ALL client RTDB access to a room and deletes the room node.
   * Step 1: Atomic RTDB transaction flips `meta.status` to `CLOSING` and clears `members`,
   *         immediately blocking client reads/writes and aborting concurrent join/playback txs.
   * Step 2: Removes the room tree from RTDB.
   * Throws on any RTDB failure — callers MUST NEVER report room closure complete if this throws.
   */
  async function revokeRoomRtdbAccess(rtdb, roomId) {
    const roomRtdb = rtdbRoomRef(rtdb, roomId);
    const closingTimestamp = clockMs();
    await roomRtdb.transaction((current) => {
      if (!current || typeof current !== 'object') {
        return null;
      }
      const nextMeta =
        current.meta && typeof current.meta === 'object' ? { ...current.meta } : {};
      nextMeta.status = 'CLOSING';
      nextMeta.closingAt = closingTimestamp;
      return {
        ...current,
        meta: nextMeta,
        members: null,
      };
    });
    await roomRtdb.remove();
  }

  /**
   * Finalizes a room from `CLOSING` -> `CLOSED` in Firestore ONLY AFTER RTDB access has been
   * revoked and purged, AND ONLY IF the caller still holds the exact active lease and task
   * generation inside the Firestore transaction.
   * Also guards room-code deletion with `roomId` ownership and never mutates an `ACTIVE` room.
   */
  async function finalizeRoomCloseInFirestore(
    roomId,
    { expectedLeaseOwner, expectedGeneration, taskRef = null } = {},
  ) {
    const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
    const closeTaskRef = taskRef || cleanupTaskRefForClose(roomId);
    const nowMs = clockMs();

    const result = await db.runTransaction(async (tx) => {
      const [roomSnap, taskSnap] = await Promise.all([tx.get(roomRef), tx.get(closeTaskRef)]);
      const check = verifyTaskLeaseAndGeneration(taskSnap, {
        expectedLeaseOwner,
        expectedGeneration,
        nowMs,
      });
      if (!check.ok) {
        return { finalized: false, reason: check.reason };
      }

      if (roomSnap.exists) {
        const roomData = roomSnap.data();
        if (roomData.status !== 'CLOSING' && roomData.status !== 'CLOSED') {
          // Never finalize or touch an ACTIVE room from a stale task
          tx.delete(closeTaskRef);
          return { finalized: false, reason: 'ROOM_ACTIVE_STALE_TASK' };
        }
      }

      let codeRef = null;
      let codeSnap = null;
      if (roomSnap.exists && roomSnap.data()?.roomCode) {
        codeRef = db
          .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
          .doc(roomSnap.data().roomCode);
        codeSnap = await tx.get(codeRef);
      }

      if (roomSnap.exists) {
        const roomData = roomSnap.data();
        tx.update(roomRef, {
          status: 'CLOSED',
          closedAt: roomData.closedAt || FieldValue.serverTimestamp(),
          rtdbCleanupState: 'COMPLETED',
          rtdbCleanupPending: {},
          updatedAt: FieldValue.serverTimestamp(),
        });
      }

      if (codeRef && codeSnap && codeSnap.exists && codeSnap.data()?.roomId === roomId) {
        tx.delete(codeRef);
      }

      tx.delete(closeTaskRef);
      return { finalized: true, reason: null };
    });

    if (!result.finalized) {
      logger.warn('finalizeRoomCloseInFirestore aborted without mutation', {
        roomId,
        taskPath: closeTaskRef.path,
        reason: result.reason,
        expectedLeaseOwner: expectedLeaseOwner || null,
        expectedGeneration: expectedGeneration || null,
      });
    }
    return result;
  }

  /**
   * Retires a stale cleanup task ONLY IF the caller still owns its exact active lease
   * and task generation.
   */
  async function retireStaleCleanupTaskInFirestore(
    taskRef,
    { expectedLeaseOwner, expectedGeneration } = {},
  ) {
    const nowMs = clockMs();
    const result = await db.runTransaction(async (tx) => {
      const taskSnap = await tx.get(taskRef);
      const check = verifyTaskLeaseAndGeneration(taskSnap, {
        expectedLeaseOwner,
        expectedGeneration,
        nowMs,
      });
      if (!check.ok) {
        return { retired: false, reason: check.reason };
      }
      tx.delete(taskRef);
      return { retired: true, reason: null };
    });
    if (!result.retired) {
      logger.warn('retireStaleCleanupTaskInFirestore aborted without deletion', {
        taskPath: taskRef.path,
        reason: result.reason,
        expectedLeaseOwner: expectedLeaseOwner || null,
        expectedGeneration: expectedGeneration || null,
      });
    }
    return result;
  }

  /**
   * Atomically revokes a single member's RTDB access using a monotonic fencing token
   * (`targetVersion`). If the member has already rejoined with a strictly higher
   * `meta.memberVersions[uid] > targetVersion`, this stale revocation aborts without touching
   * the newer membership. Otherwise it removes `members/{uid}`, `presence/{uid}`, and
   * `connectionStatus/{uid}` and records `meta.revokedMemberVersions[uid] >= targetVersion`
   * so delayed older joins can never resurrect the revoked membership.
   */
  async function revokeMemberRtdbAccess(rtdb, roomId, uid, targetVersion) {
    const roomRtdb = rtdbRoomRef(rtdb, roomId);
    const safeTargetVersion = Number.isFinite(Number(targetVersion)) ? Number(targetVersion) : 0;
    let outcomeTag = 'REVOKED';

    await roomRtdb.transaction((current) => {
      if (!current || typeof current !== 'object') {
        outcomeTag = 'ROOM_GONE';
        return; // Abort without resurrecting deleted room
      }

      const currentMeta =
        current.meta && typeof current.meta === 'object' ? { ...current.meta } : {};
      const memberVersions =
        currentMeta.memberVersions && typeof currentMeta.memberVersions === 'object'
          ? { ...currentMeta.memberVersions }
          : {};
      const revokedMemberVersions =
        currentMeta.revokedMemberVersions && typeof currentMeta.revokedMemberVersions === 'object'
          ? { ...currentMeta.revokedMemberVersions }
          : {};

      const activeRtdbVersion = Number(memberVersions[uid] || 0);
      if (activeRtdbVersion > safeTargetVersion) {
        outcomeTag = 'STALE_SUPERSEDED';
        return; // Abort: newer rejoin already superseded this leave
      }

      const nextMembers =
        current.members && typeof current.members === 'object' ? { ...current.members } : {};
      delete nextMembers[uid];

      const nextPresence =
        current.presence && typeof current.presence === 'object' ? { ...current.presence } : null;
      if (nextPresence) delete nextPresence[uid];

      const nextConn =
        current.connectionStatus && typeof current.connectionStatus === 'object'
          ? { ...current.connectionStatus }
          : null;
      if (nextConn) delete nextConn[uid];

      revokedMemberVersions[uid] = Math.max(
        Number(revokedMemberVersions[uid] || 0),
        safeTargetVersion,
      );
      currentMeta.memberVersions = memberVersions;
      currentMeta.revokedMemberVersions = revokedMemberVersions;

      const nextRoom = {
        ...current,
        meta: currentMeta,
        members: nextMembers,
      };
      if (nextPresence !== null) nextRoom.presence = nextPresence;
      if (nextConn !== null) nextRoom.connectionStatus = nextConn;
      outcomeTag = 'REVOKED';
      return nextRoom;
    });

    return { outcome: outcomeTag };
  }

  /**
   * Clears pending leave cleanup state in Firestore ONLY IF:
   * - The caller still holds the exact active lease and `taskGeneration` on `leaveTaskRef`, AND
   * - No newer leave version has superseded `targetVersion`.
   * Never deletes a newer task generation or clears a newer `rtdbCleanupPending[uid]` version.
   */
  async function finalizeMemberLeaveInFirestore(
    roomId,
    uid,
    targetVersion,
    { expectedLeaseOwner, expectedGeneration, taskRef = null } = {},
  ) {
    const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
    const leaveTaskRef = taskRef || cleanupTaskRefForLeave(roomId, uid);
    const safeTargetVersion = Number.isFinite(Number(targetVersion)) ? Number(targetVersion) : 0;
    const nowMs = clockMs();

    const result = await db.runTransaction(async (tx) => {
      const [roomSnap, taskSnap] = await Promise.all([tx.get(roomRef), tx.get(leaveTaskRef)]);
      const check = verifyTaskLeaseAndGeneration(taskSnap, {
        expectedLeaseOwner,
        expectedGeneration,
        nowMs,
      });
      if (!check.ok) {
        return { finalized: false, reason: check.reason };
      }

      const taskVersion = Number(check.data.targetVersion || 0);
      if (taskVersion > safeTargetVersion) {
        return { finalized: false, reason: 'TASK_VERSION_SUPERSEDED' };
      }

      if (roomSnap.exists) {
        const pending = { ...(roomSnap.data()?.rtdbCleanupPending || {}) };
        const storedVal = pending[uid];
        const storedVersion =
          typeof storedVal === 'number' ? storedVal : storedVal === true ? 0 : null;
        if (storedVersion !== null && storedVersion <= safeTargetVersion) {
          delete pending[uid];
          tx.update(roomRef, {
            rtdbCleanupPending: pending,
            updatedAt: FieldValue.serverTimestamp(),
          });
        }
      }

      tx.delete(leaveTaskRef);
      return { finalized: true, reason: null };
    });

    if (!result.finalized) {
      logger.warn('finalizeMemberLeaveInFirestore aborted without mutation', {
        roomId,
        uid,
        targetVersion: safeTargetVersion,
        taskPath: leaveTaskRef.path,
        reason: result.reason,
        expectedLeaseOwner: expectedLeaseOwner || null,
        expectedGeneration: expectedGeneration || null,
      });
    }
    return result;
  }

  async function rollbackNewMemberFromFirestore(roomId, uid, expectedVersion = null) {
    const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
    const participantRef = roomRef
      .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
      .doc(uid);

    await db.runTransaction(async (tx) => {
      const [roomSnap, memberSnap] = await Promise.all([
        tx.get(roomRef),
        tx.get(participantRef),
      ]);
      if (!memberSnap.exists) return;
      if (
        expectedVersion !== null &&
        Number(memberSnap.data()?.membershipVersion || 0) !== Number(expectedVersion)
      ) {
        return; // Newer join already superseded this failed join attempt
      }
      tx.delete(participantRef);
      if (roomSnap.exists) {
        const currentCount = Number(roomSnap.data()?.participantCount || 0);
        tx.update(roomRef, {
          participantCount: Math.max(0, currentCount - 1),
          updatedAt: FieldValue.serverTimestamp(),
        });
      }
    });
  }

  /**
   * 1. POST /createWatchPartyRoom
   * Premium-host-only room creation.
   * Verifies server-side Premium entitlement BEFORE any Firestore/RTDB mutation,
   * allocates a collision-checked 6-char room code, writes Firestore room/participant/code
   * atomically, and mirrors active metadata, membership & initial playbackState to RTDB
   * (with transactional Firestore rollback & best-effort RTDB cleanup if RTDB init fails).
   */
  const createWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    if (!rtdb) {
      res.status(503).json({
        error: 'RTDB_NOT_CONFIGURED',
        message: 'Realtime Database yapılandırılmamış.',
      });
      return;
    }

    try {
      const uid = decoded.uid;
      const entitlement = await requireActivePremium(uid, res, 'createWatchPartyRoom');
      if (!entitlement) return;

      const body = req.body && typeof req.body === 'object' ? req.body : {};

      const rate = await enforceRateLimit(`create_${uid}`, {
        windowMs: 5 * 60 * 1000,
        maxRequests: WATCH_PARTY_CONFIG.MAX_CREATE_ROOMS_PER_5MIN,
      });
      if (!rate.allowed) {
        res.status(429).json({
          error: 'RATE_LIMITED',
          retryAfterMs: rate.retryAfterMs,
          message: 'Çok sık oda oluşturdunuz. Lütfen biraz bekleyin.',
        });
        return;
      }

      const contentCheck = sanitizeContentPayload(body);
      if (!contentCheck.ok) {
        res.status(400).json({ error: contentCheck.error, message: contentCheck.message });
        return;
      }

      const content = contentCheck.content;
      const displayName = sanitizeDisplayName(body.displayName, decoded);
      const playbackPosition = clampNonNegativeInt(body.playbackPosition, 0);
      const liveOffset = clampNonNegativeInt(body.liveOffset, 0);
      const isPlaying = Boolean(body.isPlaying);
      const playbackSpeed = clampPlaybackSpeed(body.playbackSpeed ?? 1.0);

      let createdRoomId = null;
      let createdRoomCode = null;

      for (let attempt = 0; attempt < WATCH_PARTY_CONFIG.MAX_CODE_GENERATION_ATTEMPTS; attempt += 1) {
        const candidateCode = generateRoomCode();
        const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc();
        const codeRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES).doc(candidateCode);
        const participantRef = roomRef
          .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
          .doc(uid);

        const reserved = await db.runTransaction(async (tx) => {
          const existingCode = await tx.get(codeRef);
          if (existingCode.exists && existingCode.data()?.active === true) {
            return false;
          }

          tx.set(roomRef, {
            roomCode: candidateCode,
            hostId: uid,
            hostDisplayName: displayName,
            status: 'ACTIVE',
            contentId: content.contentId,
            contentType: content.contentType,
            contentTitle: content.contentTitle,
            normalizedTitle: content.normalizedTitle,
            tvgId: content.tvgId,
            categoryHint: content.categoryHint,
            maxParticipants: WATCH_PARTY_CONFIG.MAX_PARTICIPANTS,
            participantCount: 1,
            membershipSeq: 1,
            lastCommandSequence: 1,
            createdAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          });

          tx.set(participantRef, {
            displayName,
            role: 'HOST',
            isConnected: true,
            membershipVersion: 1,
            joinedAt: FieldValue.serverTimestamp(),
            lastActiveAt: FieldValue.serverTimestamp(),
          });

          tx.set(codeRef, {
            roomId: roomRef.id,
            hostId: uid,
            active: true,
            createdAt: FieldValue.serverTimestamp(),
          });

          return true;
        });

        if (reserved) {
          createdRoomId = roomRef.id;
          createdRoomCode = candidateCode;
          break;
        }
      }

      if (!createdRoomId || !createdRoomCode) {
        res.status(503).json({
          error: 'ROOM_CODE_ALLOCATION_FAILED',
          message: 'Benzersiz oda kodu oluşturulamadı. Lütfen tekrar deneyin.',
        });
        return;
      }

      const serverTimestamp = clockMs();
      const initialAction = isPlaying ? 'PLAY' : 'PAUSE';
      const roomRtdbRef = rtdbRoomRef(rtdb, createdRoomId);
      const initialEventRef = roomRtdbRef.child('synchronizationEvents').push();

      try {
        await roomRtdbRef.set({
          meta: {
            status: 'ACTIVE',
            hostId: uid,
            createdAt: serverTimestamp,
            memberVersions: { [uid]: 1 },
            revokedMemberVersions: {},
          },
          members: { [uid]: true },
          playbackState: {
            roomId: createdRoomId,
            contentId: content.contentId,
            contentType: content.contentType,
            contentTitle: content.contentTitle,
            normalizedTitle: content.normalizedTitle,
            tvgId: content.tvgId,
            categoryHint: content.categoryHint,
            playbackPosition,
            isPlaying,
            playbackSpeed,
            serverTimestamp,
            liveOffset,
            commandSequence: 1,
            hostId: uid,
            action: initialAction,
          },
          synchronizationEvents: {
            [initialEventRef.key]: {
              roomId: createdRoomId,
              action: initialAction,
              commandSequence: 1,
              actorUid: uid,
              targetPositionMs: playbackPosition,
              liveOffsetMs: liveOffset,
              playbackSpeed,
              contentId: content.contentId,
              contentTitle: content.contentTitle,
              serverTimestamp,
            },
          },
        });
      } catch (rtdbErr) {
        logger.error('createWatchPartyRoom RTDB init failed; rolling back Firestore room', {
          roomId: createdRoomId,
          roomCode: createdRoomCode,
          uid,
          message: rtdbErr?.message || String(rtdbErr),
        });
        try {
          await roomRtdbRef.remove();
        } catch (cleanupErr) {
          logger.warn('createWatchPartyRoom best-effort RTDB remove after init failure threw', {
            roomId: createdRoomId,
            uid,
            message: cleanupErr?.message || String(cleanupErr),
          });
        }
        try {
          const rollbackRoomRef = db
            .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS)
            .doc(createdRoomId);
          const rollbackCodeRef = db
            .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
            .doc(createdRoomCode);
          const rollbackParticipantRef = rollbackRoomRef
            .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
            .doc(uid);

          await db.runTransaction(async (tx) => {
            const [roomSnap, codeSnap, memberSnap] = await Promise.all([
              tx.get(rollbackRoomRef),
              tx.get(rollbackCodeRef),
              tx.get(rollbackParticipantRef),
            ]);
            if (roomSnap.exists) {
              tx.update(rollbackRoomRef, {
                status: 'CLOSED',
                participantCount: 0,
                closedAt: FieldValue.serverTimestamp(),
                updatedAt: FieldValue.serverTimestamp(),
              });
            }
            if (memberSnap.exists) {
              tx.delete(rollbackParticipantRef);
            }
            if (codeSnap.exists && codeSnap.data()?.roomId === createdRoomId) {
              tx.delete(rollbackCodeRef);
            }
          });
        } catch (rollbackErr) {
          logger.error('createWatchPartyRoom Firestore rollback failed', {
            roomId: createdRoomId,
            roomCode: createdRoomCode,
            uid,
            message: rollbackErr?.message || String(rollbackErr),
          });
          await recordCleanupTaskFailure(
            cleanupTaskRefForClose(createdRoomId),
            rollbackErr,
            {
              action: 'createWatchPartyRoom_rollback',
              roomId: createdRoomId,
              uid,
            },
            {
              taskType: 'CLOSE_ROOM',
              roomId: createdRoomId,
              requestedBy: uid,
            },
          );
        }
        throw rtdbErr;
      }

      logger.info('WatchParty room created', {
        roomId: createdRoomId,
        hostId: uid,
        basePlanId: entitlement.basePlanId,
        contentType: content.contentType,
      });

      res.status(200).json({
        roomId: createdRoomId,
        roomCode: createdRoomCode,
        hostId: uid,
        commandSequence: 1,
        serverTimestamp,
      });
    } catch (err) {
      logger.error('createWatchPartyRoom failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'CREATE_ROOM_FAILED',
        message: 'Birlikte İzle odası oluşturulamadı.',
      });
    }
  };

  /**
   * 2. POST /joinWatchPartyRoom
   * Open to BOTH Free and Premium authenticated non-anonymous users.
   * Validates 6-char room code, enforces brute-force lockout and 10-participant capacity,
   * adds member atomically in Firestore, and mirrors membership into RTDB via a
   * non-resurrecting transaction (with Firestore rollback if room closed concurrently
   * or if RTDB fails).
   */
  const joinWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    if (!rtdb) {
      res.status(503).json({
        error: 'RTDB_NOT_CONFIGURED',
        message: 'Realtime Database yapılandırılmamış.',
      });
      return;
    }

    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};

      const lockout = await checkJoinLockout(uid);
      if (lockout.locked) {
        res.status(429).json({
          error: 'TOO_MANY_FAILED_ATTEMPTS',
          retryAfterMs: lockout.retryAfterMs,
          message: 'Çok fazla hatalı oda kodu denemesi yapıldı. Lütfen bekleyip tekrar deneyin.',
        });
        return;
      }

      const roomCode = normalizeRoomCode(body.roomCode);
      if (!isValidRoomCode(roomCode)) {
        const failRate = await recordJoinFailure(uid);
        if (!failRate.allowed) {
          res.status(429).json({
            error: 'TOO_MANY_FAILED_ATTEMPTS',
            retryAfterMs: failRate.retryAfterMs,
          });
          return;
        }
        res.status(400).json({
          error: 'INVALID_ROOM_CODE',
          message: 'Oda kodu 6 karakterli harf ve rakamlardan oluşmalıdır.',
        });
        return;
      }

      const displayName = sanitizeDisplayName(body.displayName, decoded);
      const codeRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES).doc(roomCode);

      const txOutcome = await db.runTransaction(async (tx) => {
        const codeSnap = await tx.get(codeRef);
        if (!codeSnap.exists || !codeSnap.data()?.roomId) {
          return { status: 'NOT_FOUND' };
        }
        const roomId = codeSnap.data().roomId;
        const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
        const roomSnap = await tx.get(roomRef);
        if (!roomSnap.exists) {
          return { status: 'NOT_FOUND' };
        }

        const roomData = roomSnap.data();
        if (roomData.status !== 'ACTIVE') {
          return { status: 'CLOSED' };
        }

        const participantRef = roomRef
          .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
          .doc(uid);
        const leaveTaskRef = cleanupTaskRefForLeave(roomId, uid);
        const [existingMember, existingLeaveTask] = await Promise.all([
          tx.get(participantRef),
          tx.get(leaveTaskRef),
        ]);

        const nextMembershipSeq = Number(roomData.membershipSeq || 0) + 1;
        const nextPendingCleanup = { ...(roomData.rtdbCleanupPending || {}) };
        const hadPendingLeaveForUid = Object.prototype.hasOwnProperty.call(nextPendingCleanup, uid);
        if (hadPendingLeaveForUid) {
          delete nextPendingCleanup[uid];
        }

        if (existingMember.exists) {
          const existingVersion = Number(existingMember.data()?.membershipVersion || 0);
          const effectiveVersion = Math.max(existingVersion, nextMembershipSeq);
          tx.set(
            participantRef,
            {
              displayName,
              isConnected: true,
              membershipVersion: effectiveVersion,
              lastActiveAt: FieldValue.serverTimestamp(),
            },
            { merge: true },
          );
          tx.update(roomRef, {
            membershipSeq: effectiveVersion,
            rtdbCleanupPending: nextPendingCleanup,
            updatedAt: FieldValue.serverTimestamp(),
          });
          if (existingLeaveTask.exists) {
            tx.delete(leaveTaskRef);
          }
          return {
            status: 'OK',
            roomId,
            roomData,
            wasExistingMember: true,
            membershipVersion: effectiveVersion,
            role: existingMember.data()?.role || (roomData.hostId === uid ? 'HOST' : 'MEMBER'),
            participantCount: Number(roomData.participantCount || 1),
          };
        }

        const currentCount = Number(roomData.participantCount || 0);
        const maxParticipants = Number(
          roomData.maxParticipants || WATCH_PARTY_CONFIG.MAX_PARTICIPANTS,
        );
        if (currentCount >= maxParticipants) {
          return { status: 'FULL' };
        }

        const nextCount = currentCount + 1;
        tx.set(participantRef, {
          displayName,
          role: 'MEMBER',
          isConnected: true,
          membershipVersion: nextMembershipSeq,
          joinedAt: FieldValue.serverTimestamp(),
          lastActiveAt: FieldValue.serverTimestamp(),
        });
        tx.update(roomRef, {
          participantCount: nextCount,
          membershipSeq: nextMembershipSeq,
          rtdbCleanupPending: nextPendingCleanup,
          updatedAt: FieldValue.serverTimestamp(),
        });
        if (existingLeaveTask.exists) {
          tx.delete(leaveTaskRef);
        }

        return {
          status: 'OK',
          roomId,
          roomData,
          wasExistingMember: false,
          membershipVersion: nextMembershipSeq,
          role: 'MEMBER',
          participantCount: nextCount,
        };
      });

      if (txOutcome.status === 'NOT_FOUND') {
        const failRate = await recordJoinFailure(uid);
        if (!failRate.allowed) {
          res.status(429).json({
            error: 'TOO_MANY_FAILED_ATTEMPTS',
            retryAfterMs: failRate.retryAfterMs,
          });
          return;
        }
        res.status(404).json({
          error: 'ROOM_NOT_FOUND',
          message: 'Bu oda koduna ait aktif bir oda bulunamadı.',
        });
        return;
      }

      if (txOutcome.status === 'CLOSED') {
        res.status(410).json({
          error: 'ROOM_CLOSED',
          message: 'Bu Birlikte İzle odası kapatılmış.',
        });
        return;
      }

      if (txOutcome.status === 'FULL') {
        res.status(409).json({
          error: 'ROOM_FULL',
          message: `Bu oda dolu (en fazla ${WATCH_PARTY_CONFIG.MAX_PARTICIPANTS} kişi).`,
        });
        return;
      }

      // Mirror verified membership into RTDB via a fail-closed, non-resurrecting, fenced
      // transaction so a late join can NEVER resurrect a closing/deleted room or a revoked leave.
      const roomRtdb = rtdbRoomRef(rtdb, txOutcome.roomId);
      const targetVersion = Number(txOutcome.membershipVersion || 1);
      let rtdbAbortReason = null;
      let rtdbTx;
      try {
        rtdbTx = await roomRtdb.transaction((current) => {
          if (
            !current ||
            typeof current !== 'object' ||
            !current.playbackState ||
            !current.meta ||
            typeof current.meta !== 'object' ||
            current.meta.status !== 'ACTIVE'
          ) {
            rtdbAbortReason = 'ROOM_CLOSED';
            return; // Abort: room missing meta or closing/closed/deleted — NEVER resurrect!
          }
          const currentMeta = { ...current.meta };
          const memberVersions =
            currentMeta.memberVersions && typeof currentMeta.memberVersions === 'object'
              ? { ...currentMeta.memberVersions }
              : {};
          const revokedMemberVersions =
            currentMeta.revokedMemberVersions &&
            typeof currentMeta.revokedMemberVersions === 'object'
              ? { ...currentMeta.revokedMemberVersions }
              : {};

          const revokedVersion = Number(revokedMemberVersions[uid] || 0);
          if (targetVersion <= revokedVersion) {
            rtdbAbortReason = 'MEMBERSHIP_REVOKED';
            return; // Abort: delayed join for an already-revoked membership version
          }

          const existingRtdbVersion = Number(memberVersions[uid] || 0);
          if (existingRtdbVersion > targetVersion) {
            rtdbAbortReason = 'SUPERSEDED_BY_NEWER_JOIN';
            return; // Abort: newer join already committed
          }

          const members =
            current.members && typeof current.members === 'object'
              ? { ...current.members }
              : {};
          members[uid] = true;
          memberVersions[uid] = targetVersion;
          currentMeta.memberVersions = memberVersions;
          currentMeta.revokedMemberVersions = revokedMemberVersions;

          return {
            ...current,
            meta: currentMeta,
            members,
          };
        });
      } catch (rtdbErr) {
        logger.error('joinWatchPartyRoom RTDB membership mirror failed; compensating Firestore', {
          roomId: txOutcome.roomId,
          uid,
          wasExistingMember: txOutcome.wasExistingMember,
          membershipVersion: targetVersion,
          message: rtdbErr?.message || String(rtdbErr),
        });
        if (!txOutcome.wasExistingMember) {
          try {
            await rollbackNewMemberFromFirestore(txOutcome.roomId, uid, targetVersion);
          } catch (rollbackErr) {
            logger.error('joinWatchPartyRoom Firestore compensation failed', {
              roomId: txOutcome.roomId,
              uid,
              membershipVersion: targetVersion,
              message: rollbackErr?.message || String(rollbackErr),
            });
          }
        }
        throw rtdbErr;
      }

      if (!rtdbTx || !rtdbTx.committed) {
        if (!txOutcome.wasExistingMember && rtdbAbortReason !== 'SUPERSEDED_BY_NEWER_JOIN') {
          try {
            await rollbackNewMemberFromFirestore(txOutcome.roomId, uid, targetVersion);
          } catch (rollbackErr) {
            logger.error('joinWatchPartyRoom aborted-RTDB Firestore compensation failed', {
              roomId: txOutcome.roomId,
              uid,
              rtdbAbortReason,
              message: rollbackErr?.message || String(rollbackErr),
            });
          }
        }
        if (rtdbAbortReason === 'MEMBERSHIP_REVOKED') {
          res.status(409).json({
            error: 'JOIN_SUPERSEDED',
            message: 'Odaya katılım isteği eş zamanlı ayrılma nedeniyle iptal edildi. Lütfen tekrar deneyin.',
          });
          return;
        }
        res.status(410).json({
          error: 'ROOM_CLOSED',
          message: 'Bu Birlikte İzle odası kapatılmış.',
        });
        return;
      }

      await clearJoinFailures(uid);

      const roomData = txOutcome.roomData;
      res.status(200).json({
        roomId: txOutcome.roomId,
        roomCode: roomData.roomCode || roomCode,
        hostId: roomData.hostId || '',
        role: txOutcome.role,
        participantCount: txOutcome.participantCount,
        contentId: roomData.contentId || '',
        contentType: roomData.contentType || 'LIVE_TV',
        contentTitle: roomData.contentTitle || '',
        normalizedTitle: roomData.normalizedTitle || '',
        tvgId: roomData.tvgId || '',
        categoryHint: roomData.categoryHint || '',
      });
    } catch (err) {
      logger.error('joinWatchPartyRoom failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'JOIN_ROOM_FAILED',
        message: 'Odaya katılım tamamlanamadı.',
      });
    }
  };

  /**
   * 3. POST /leaveWatchPartyRoom
   * Open to active members and hosts (even if host's Premium has expired).
   * Security & Consistency Guarantees:
   * - Fail-closed when RTDB is unavailable (`503 RTDB_NOT_CONFIGURED`) — NEVER returns 200.
   * - Unauthorized non-members receive `403 NOT_ROOM_MEMBER` with ZERO Firestore/RTDB writes.
   * - Phase 1 (Firestore tx): Transitions host/last-member rooms to `CLOSING` (not `CLOSED`!)
   *   or removes regular member & decrements `participantCount` ONCE, while atomically persisting
   *   a durable fenced cleanup task in `watch_party_cleanup_tasks`.
   * - Phase 2 (RTDB): Atomically revokes room/member RTDB access with monotonic `targetVersion`
   *   fencing so a stale leave NEVER deletes a newer rejoin. On RTDB failure, returns 500
   *   (`cleanupPending: true`) and leaves the durable task `PENDING` — NEVER returns 200.
   * - Phase 3 (Firestore tx): Finalizes `CLOSING -> CLOSED` or clears pending leave task.
   * - Guards room code deletion with `codeSnap.data()?.roomId === roomId`.
   */
  const leaveWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    if (!rtdb) {
      logger.error('leaveWatchPartyRoom aborted: RTDB is not configured', {
        uid: decoded.uid,
      });
      res.status(503).json({
        error: 'RTDB_NOT_CONFIGURED',
        message: 'Realtime Database yapılandırılmamış; çıkış erişimi iptal edilemedi.',
      });
      return;
    }

    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const roomId = typeof body.roomId === 'string' ? body.roomId.trim() : '';

      if (!isValidSafeId(roomId)) {
        res.status(400).json({ error: 'INVALID_ROOM_ID' });
        return;
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
      const participantRef = roomRef
        .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
        .doc(uid);
      const leaveTaskRef = cleanupTaskRefForLeave(roomId, uid);
      const closeTaskRef = cleanupTaskRefForClose(roomId);

      const outcome = await db.runTransaction(async (tx) => {
        const [roomSnap, memberSnap, leaveTaskSnap, closeTaskSnap] = await Promise.all([
          tx.get(roomRef),
          tx.get(participantRef),
          tx.get(leaveTaskRef),
          tx.get(closeTaskRef),
        ]);
        if (!roomSnap.exists) {
          return {
            status: 'NOT_FOUND',
            roomClosed: false,
            targetVersion: 0,
          };
        }

        const roomData = roomSnap.data();
        const isHost = roomData.hostId === uid;
        const pendingCleanupMap =
          roomData.rtdbCleanupPending && typeof roomData.rtdbCleanupPending === 'object'
            ? roomData.rtdbCleanupPending
            : {};
        const hasPendingLeaveCleanup =
          Object.prototype.hasOwnProperty.call(pendingCleanupMap, uid) ||
          (leaveTaskSnap.exists && leaveTaskSnap.data()?.status === 'PENDING');

        if (!memberSnap.exists && !isHost && !hasPendingLeaveCleanup) {
          return {
            status: 'NOT_MEMBER',
            roomClosed: false,
            targetVersion: 0,
          };
        }

        const currentCount = Number(roomData.participantCount || 0);
        const nextCount = memberSnap.exists ? Math.max(0, currentCount - 1) : currentCount;
        const shouldClose =
          isHost ||
          nextCount === 0 ||
          roomData.status === 'CLOSING' ||
          roomData.status === 'CLOSED';

        let codeRef = null;
        let codeSnap = null;
        if (shouldClose && roomData.roomCode) {
          codeRef = db
            .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
            .doc(roomData.roomCode);
          codeSnap = await tx.get(codeRef);
        }

        if (memberSnap.exists) {
          tx.delete(participantRef);
        }

        if (shouldClose) {
          const alreadyFinalizedClosed =
            roomData.status === 'CLOSED' && !closeTaskSnap.exists;
          let inlineLeaseOwner = null;
          let taskGeneration = 0;
          let attempts = 0;

          if (!alreadyFinalizedClosed) {
            const nowMs = clockMs();
            const existingCloseGen = Number(
              closeTaskSnap.exists ? closeTaskSnap.data()?.taskGeneration || 0 : 0,
            );
            taskGeneration =
              Math.max(Number(roomData.cleanupGenerationSeq || 0), existingCloseGen) + 1;
            inlineLeaseOwner = `inline_leave_close_${uid}_${crypto.randomBytes(6).toString('hex')}`;
            const leaseExpiresAtMs = nowMs + WATCH_PARTY_CONFIG.CLEANUP_INLINE_LEASE_TTL_MS;
            attempts = Number(closeTaskSnap.exists ? closeTaskSnap.data()?.attempts || 0 : 0) + 1;

            tx.update(roomRef, {
              status: 'CLOSING',
              participantCount: nextCount,
              cleanupGenerationSeq: taskGeneration,
              closingAt: roomData.closingAt || FieldValue.serverTimestamp(),
              rtdbCleanupState: 'PENDING',
              updatedAt: FieldValue.serverTimestamp(),
            });
            tx.set(
              closeTaskRef,
              {
                taskType: 'CLOSE_ROOM',
                roomId,
                requestedBy: uid,
                status: 'PENDING',
                taskGeneration,
                attempts,
                leaseOwner: inlineLeaseOwner,
                leaseExpiresAtMs,
                nextAttemptAtMs: 0,
                eligibleAtMs: computeEligibleAtMs(0, leaseExpiresAtMs),
                createdAt:
                  (closeTaskSnap.exists && closeTaskSnap.data()?.createdAt) ||
                  FieldValue.serverTimestamp(),
                updatedAt: FieldValue.serverTimestamp(),
              },
              { merge: true },
            );
          }

          if (leaveTaskSnap.exists) {
            tx.delete(leaveTaskRef);
          }

          if (codeRef && codeSnap && codeSnap.exists && codeSnap.data()?.roomId === roomId) {
            tx.delete(codeRef);
          }

          return {
            status: 'OK',
            roomClosed: true,
            alreadyFinalizedClosed,
            targetVersion: 0,
            inlineLeaseOwner,
            taskGeneration,
            attempts,
          };
        }

        // Regular member leaving an ACTIVE room
        const storedPendingVal = pendingCleanupMap[uid];
        const fallbackPendingVersion =
          typeof storedPendingVal === 'number' ? storedPendingVal : 0;
        const targetVersion = memberSnap.exists
          ? Number(memberSnap.data()?.membershipVersion || 0)
          : Number(
              (leaveTaskSnap.exists && leaveTaskSnap.data()?.targetVersion) ??
                fallbackPendingVersion,
            );

        const leaveNowMs = clockMs();
        const existingLeaveGen = Number(
          leaveTaskSnap.exists ? leaveTaskSnap.data()?.taskGeneration || 0 : 0,
        );
        const taskGeneration =
          Math.max(Number(roomData.cleanupGenerationSeq || 0), existingLeaveGen) + 1;
        const inlineLeaseOwner = `inline_leave_${uid}_${crypto.randomBytes(6).toString('hex')}`;
        const leaseExpiresAtMs = leaveNowMs + WATCH_PARTY_CONFIG.CLEANUP_INLINE_LEASE_TTL_MS;
        const attempts = Number(leaveTaskSnap.exists ? leaveTaskSnap.data()?.attempts || 0 : 0) + 1;

        const nextPendingMap = { ...pendingCleanupMap, [uid]: targetVersion };
        tx.update(roomRef, {
          participantCount: nextCount,
          cleanupGenerationSeq: taskGeneration,
          rtdbCleanupPending: nextPendingMap,
          updatedAt: FieldValue.serverTimestamp(),
        });

        tx.set(
          leaveTaskRef,
          {
            taskType: 'REVOKE_MEMBER',
            roomId,
            uid,
            targetVersion,
            status: 'PENDING',
            taskGeneration,
            attempts,
            leaseOwner: inlineLeaseOwner,
            leaseExpiresAtMs,
            nextAttemptAtMs: 0,
            eligibleAtMs: computeEligibleAtMs(0, leaseExpiresAtMs),
            createdAt:
              (leaveTaskSnap.exists && leaveTaskSnap.data()?.createdAt) ||
              FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          },
          { merge: true },
        );

        return {
          status: 'OK',
          roomClosed: false,
          alreadyFinalizedClosed: false,
          targetVersion,
          inlineLeaseOwner,
          taskGeneration,
          attempts,
        };
      });

      if (outcome.status === 'NOT_FOUND') {
        res.status(404).json({
          error: 'ROOM_NOT_FOUND',
          message: 'Bu oda bulunamadı.',
        });
        return;
      }

      if (outcome.status === 'NOT_MEMBER') {
        res.status(403).json({
          error: 'NOT_ROOM_MEMBER',
          message: 'Bu odanın aktif üyesi değilsiniz.',
        });
        return;
      }

      // Phase 2: Authoritative RTDB access revocation BEFORE reporting success
      try {
        if (outcome.roomClosed) {
          await revokeRoomRtdbAccess(rtdb, roomId);
        } else {
          await revokeMemberRtdbAccess(rtdb, roomId, uid, outcome.targetVersion);
        }
      } catch (rtdbErr) {
        logger.error('leaveWatchPartyRoom RTDB revocation failed; durable cleanup remains PENDING', {
          roomId,
          uid,
          roomClosed: outcome.roomClosed,
          targetVersion: outcome.targetVersion,
          message: rtdbErr?.message || String(rtdbErr),
        });
        if (!outcome.alreadyFinalizedClosed) {
          await recordCleanupTaskFailure(
            outcome.roomClosed ? closeTaskRef : leaveTaskRef,
            rtdbErr,
            {
              action: 'leaveWatchPartyRoom',
              roomId,
              uid,
              roomClosed: outcome.roomClosed,
            },
            {
              expectedLeaseOwner: outcome.inlineLeaseOwner,
              expectedGeneration: outcome.taskGeneration,
              attempts: outcome.attempts,
            },
          );
        }
        res.status(500).json({
          error: 'LEAVE_ROOM_FAILED',
          cleanupPending: true,
          message: 'Gerçek zamanlı oda erişimi iptal edilemedi. Lütfen tekrar deneyin.',
        });
        return;
      }

      // Phase 3: Finalize Firestore only after RTDB access revocation succeeded
      if (outcome.roomClosed) {
        if (!outcome.alreadyFinalizedClosed) {
          await finalizeRoomCloseInFirestore(roomId, {
            expectedLeaseOwner: outcome.inlineLeaseOwner,
            expectedGeneration: outcome.taskGeneration,
            taskRef: closeTaskRef,
          });
        }
      } else {
        await finalizeMemberLeaveInFirestore(roomId, uid, outcome.targetVersion, {
          expectedLeaseOwner: outcome.inlineLeaseOwner,
          expectedGeneration: outcome.taskGeneration,
          taskRef: leaveTaskRef,
        });
      }

      res.status(200).json({ ok: true, roomClosed: outcome.roomClosed });
    } catch (err) {
      logger.error('leaveWatchPartyRoom failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'LEAVE_ROOM_FAILED',
        message: 'Odadan çıkış işlemi tamamlanamadı.',
      });
    }
  };

  /**
   * 4. POST /closeWatchPartyRoom
   * Host-only idempotent endpoint using a safe 3-phase CLOSING -> RTDB revoke -> CLOSED flow:
   * - Fail-closed if RTDB is unavailable (`503 RTDB_NOT_CONFIGURED`) — NEVER returns 200.
   * - Phase 1 (Firestore tx): Moves room to `CLOSING`, deletes room code ONLY IF still owned by
   *   this `roomId`, and atomically creates a durable `CLOSE_ROOM` cleanup task.
   * - Phase 2 (RTDB): Atomically sets `meta.status = 'CLOSING'` & clears `members`, then removes
   *   the RTDB room node. On any RTDB error, keeps room `CLOSING` with task `PENDING` and returns
   *   500 (`cleanupPending: true`) — NEVER reports closure succeeded.
   * - Phase 3 (Firestore tx): Marks room `CLOSED` and clears the durable cleanup task.
   * Allowed even if the host's Premium subscription has expired.
   */
  const closeWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    if (!rtdb) {
      logger.error('closeWatchPartyRoom aborted: RTDB is not configured', {
        uid: decoded.uid,
      });
      res.status(503).json({
        error: 'RTDB_NOT_CONFIGURED',
        message: 'Realtime Database yapılandırılmamış; oda kapatılamadı.',
      });
      return;
    }

    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const roomId = typeof body.roomId === 'string' ? body.roomId.trim() : '';

      if (!isValidSafeId(roomId)) {
        res.status(400).json({ error: 'INVALID_ROOM_ID' });
        return;
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
      const closeTaskRef = cleanupTaskRefForClose(roomId);

      // Phase 1: Atomic Firestore transition to CLOSING + durable cleanup task creation
      const outcome = await db.runTransaction(async (tx) => {
        const [roomSnap, closeTaskSnap] = await Promise.all([
          tx.get(roomRef),
          tx.get(closeTaskRef),
        ]);
        if (!roomSnap.exists) return { status: 'NOT_FOUND' };
        const roomData = roomSnap.data();
        if (roomData.hostId !== uid) return { status: 'FORBIDDEN' };

        const alreadyClosed = roomData.status === 'CLOSED' && !closeTaskSnap.exists;
        let codeRef = null;
        let codeSnap = null;
        if (roomData.roomCode) {
          codeRef = db
            .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
            .doc(roomData.roomCode);
          codeSnap = await tx.get(codeRef);
        }

        let inlineLeaseOwner = null;
        let taskGeneration = 0;
        let attempts = 0;

        if (!alreadyClosed) {
          const closeNowMs = clockMs();
          const existingCloseGen = Number(
            closeTaskSnap.exists ? closeTaskSnap.data()?.taskGeneration || 0 : 0,
          );
          taskGeneration =
            Math.max(Number(roomData.cleanupGenerationSeq || 0), existingCloseGen) + 1;
          inlineLeaseOwner = `inline_close_${uid}_${crypto.randomBytes(6).toString('hex')}`;
          const leaseExpiresAtMs = closeNowMs + WATCH_PARTY_CONFIG.CLEANUP_INLINE_LEASE_TTL_MS;
          attempts = Number(closeTaskSnap.exists ? closeTaskSnap.data()?.attempts || 0 : 0) + 1;

          tx.update(roomRef, {
            status: 'CLOSING',
            cleanupGenerationSeq: taskGeneration,
            closingAt: roomData.closingAt || FieldValue.serverTimestamp(),
            rtdbCleanupState: 'PENDING',
            updatedAt: FieldValue.serverTimestamp(),
          });
          tx.set(
            closeTaskRef,
            {
              taskType: 'CLOSE_ROOM',
              roomId,
              requestedBy: uid,
              status: 'PENDING',
              taskGeneration,
              attempts,
              leaseOwner: inlineLeaseOwner,
              leaseExpiresAtMs,
              nextAttemptAtMs: 0,
              eligibleAtMs: computeEligibleAtMs(0, leaseExpiresAtMs),
              createdAt:
                (closeTaskSnap.exists && closeTaskSnap.data()?.createdAt) ||
                FieldValue.serverTimestamp(),
              updatedAt: FieldValue.serverTimestamp(),
            },
            { merge: true },
          );
        }

        // Guard code deletion so a reused code belonging to a newer room is NEVER deleted
        if (codeRef && codeSnap && codeSnap.exists && codeSnap.data()?.roomId === roomId) {
          tx.delete(codeRef);
        }

        return { status: 'OK', alreadyClosed, inlineLeaseOwner, taskGeneration, attempts };
      });

      if (outcome.status === 'NOT_FOUND') {
        res.status(404).json({ error: 'ROOM_NOT_FOUND' });
        return;
      }
      if (outcome.status === 'FORBIDDEN') {
        res.status(403).json({
          error: 'FORBIDDEN_HOST_ONLY',
          message: 'Odayı yalnızca oda sahibi kapatabilir.',
        });
        return;
      }

      // Phase 2: Atomic RTDB revocation + removal BEFORE reporting closure complete
      try {
        await revokeRoomRtdbAccess(rtdb, roomId);
      } catch (rtdbErr) {
        logger.error('closeWatchPartyRoom RTDB revocation failed; room remains CLOSING', {
          roomId,
          uid,
          message: rtdbErr?.message || String(rtdbErr),
        });
        if (!outcome.alreadyClosed) {
          await recordCleanupTaskFailure(
            closeTaskRef,
            rtdbErr,
            {
              action: 'closeWatchPartyRoom',
              roomId,
              uid,
            },
            {
              expectedLeaseOwner: outcome.inlineLeaseOwner,
              expectedGeneration: outcome.taskGeneration,
              attempts: outcome.attempts,
            },
          );
        }
        res.status(500).json({
          error: 'CLOSE_ROOM_FAILED',
          cleanupPending: true,
          message: 'Gerçek zamanlı oda erişimi iptal edilemedi. Oda kapatma yeniden denenecek.',
        });
        return;
      }

      // Phase 3: Finalize Firestore room to CLOSED and remove durable cleanup task
      if (!outcome.alreadyClosed) {
        await finalizeRoomCloseInFirestore(roomId, {
          expectedLeaseOwner: outcome.inlineLeaseOwner,
          expectedGeneration: outcome.taskGeneration,
          taskRef: closeTaskRef,
        });
      }

      res.status(200).json({ ok: true, alreadyClosed: outcome.alreadyClosed });
    } catch (err) {
      logger.error('closeWatchPartyRoom failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'CLOSE_ROOM_FAILED',
        message: 'Oda kapatılamadı.',
      });
    }
  };

  /**
   * 5. POST /sendPlaybackCommand
   * Strictly host-only AND active-Premium-only playback command writer.
   * Atomically verifies room existence/active state inside RTDB transaction (never
   * resurrecting a closed room), increments `commandSequence`, appends & prunes
   * `synchronizationEvents` atomically, and applies monotonic transactional Firestore
   * updates on `CONTENT_CHANGE`.
   */
  const sendPlaybackCommandHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    if (!rtdb) {
      res.status(503).json({
        error: 'RTDB_NOT_CONFIGURED',
        message: 'Realtime Database yapılandırılmamış.',
      });
      return;
    }

    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const roomId = typeof body.roomId === 'string' ? body.roomId.trim() : '';
      const action =
        typeof body.action === 'string' ? body.action.trim().toUpperCase() : '';

      if (!isValidSafeId(roomId) || !ALLOWED_ACTIONS.has(action)) {
        res.status(400).json({ error: 'INVALID_COMMAND' });
        return;
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
      const roomSnap = await roomRef.get();
      if (!roomSnap.exists) {
        res.status(404).json({ error: 'ROOM_NOT_FOUND' });
        return;
      }
      const roomData = roomSnap.data();
      if (roomData.status !== 'ACTIVE') {
        res.status(410).json({ error: 'ROOM_CLOSED' });
        return;
      }
      if (roomData.hostId !== uid) {
        res.status(403).json({
          error: 'FORBIDDEN_HOST_ONLY',
          message: 'Oynatma kontrolü yalnızca oda sahibine aittir.',
        });
        return;
      }

      // Host must still hold server-verified active Premium to issue playback commands
      const entitlement = await requireActivePremium(uid, res, 'sendPlaybackCommand');
      if (!entitlement) return;

      const rate = await enforceRateLimit(`cmd_${uid}_${roomId}`, {
        windowMs: 15 * 1000,
        maxRequests: WATCH_PARTY_CONFIG.MAX_COMMANDS_PER_15SEC,
      });
      if (!rate.allowed) {
        res.status(429).json({
          error: 'RATE_LIMITED',
          retryAfterMs: rate.retryAfterMs,
        });
        return;
      }

      let nextContent = {
        contentId: roomData.contentId || '',
        contentType: roomData.contentType || 'LIVE_TV',
        contentTitle: roomData.contentTitle || '',
        normalizedTitle: roomData.normalizedTitle || '',
        tvgId: roomData.tvgId || '',
        categoryHint: roomData.categoryHint || '',
      };

      if (action === 'CONTENT_CHANGE' || typeof body.contentId === 'string') {
        const check = sanitizeContentPayload(body);
        if (!check.ok) {
          res.status(400).json({ error: check.error, message: check.message });
          return;
        }
        nextContent = check.content;
      }

      const playbackPosition = clampNonNegativeInt(body.playbackPosition, 0);
      const liveOffset = clampNonNegativeInt(body.liveOffset, 0);
      const isPlaying =
        action === 'PAUSE'
          ? false
          : action === 'PLAY' || action === 'RESUME'
            ? true
            : Boolean(body.isPlaying);
      const playbackSpeed = clampPlaybackSpeed(body.playbackSpeed ?? 1.0);
      const serverTimestamp = clockMs();

      const roomRtdb = rtdbRoomRef(rtdb, roomId);
      const eventKey = roomRtdb.child('synchronizationEvents').push().key;

      const txResult = await roomRtdb.transaction((current) => {
        if (
          !current ||
          typeof current !== 'object' ||
          !current.playbackState ||
          !current.meta ||
          typeof current.meta !== 'object' ||
          current.meta.status !== 'ACTIVE' ||
          !current.members ||
          current.members[uid] !== true
        ) {
          return; // Abort: room missing meta, closing/closed, or deleted — NEVER resurrect!
        }

        const prevSeq = Number(current.playbackState.commandSequence || 0);
        const nextSeq = prevSeq + 1;

        const nextPlaybackState = {
          roomId,
          contentId: nextContent.contentId,
          contentType: nextContent.contentType,
          contentTitle: nextContent.contentTitle,
          normalizedTitle: nextContent.normalizedTitle,
          tvgId: nextContent.tvgId,
          categoryHint: nextContent.categoryHint,
          playbackPosition,
          isPlaying,
          playbackSpeed,
          serverTimestamp,
          liveOffset,
          commandSequence: nextSeq,
          hostId: uid,
          action,
        };

        const rawEvents =
          current.synchronizationEvents && typeof current.synchronizationEvents === 'object'
            ? { ...current.synchronizationEvents }
            : {};
        rawEvents[eventKey] = {
          roomId,
          action,
          commandSequence: nextSeq,
          actorUid: uid,
          targetPositionMs: playbackPosition,
          liveOffsetMs: liveOffset,
          playbackSpeed,
          contentId: nextContent.contentId,
          contentTitle: nextContent.contentTitle,
          serverTimestamp,
        };

        const prunedEvents = pruneSyncEventsMap(
          rawEvents,
          WATCH_PARTY_CONFIG.MAX_SYNC_EVENTS_RETAINED,
        );

        return {
          ...current,
          playbackState: nextPlaybackState,
          synchronizationEvents: prunedEvents,
        };
      });

      if (!txResult || !txResult.committed) {
        res.status(410).json({
          error: 'ROOM_CLOSED',
          message: 'Bu Birlikte İzle odası kapatılmış.',
        });
        return;
      }

      const finalRoomState = txResult.snapshot.val();
      const commandSequence = Number(finalRoomState?.playbackState?.commandSequence || 1);

      // Monotonic Firestore metadata update so a slower earlier CONTENT_CHANGE
      // can NEVER overwrite a newer content change or mutate a closed room.
      if (action === 'CONTENT_CHANGE') {
        await db.runTransaction(async (tx) => {
          const latestSnap = await tx.get(roomRef);
          if (!latestSnap.exists) return;
          const latestData = latestSnap.data();
          if (latestData.status !== 'ACTIVE' || latestData.hostId !== uid) return;
          const latestSeq = Number(latestData.lastCommandSequence || 0);
          if (commandSequence <= latestSeq) return;

          tx.update(roomRef, {
            contentId: nextContent.contentId,
            contentType: nextContent.contentType,
            contentTitle: nextContent.contentTitle,
            normalizedTitle: nextContent.normalizedTitle,
            tvgId: nextContent.tvgId,
            categoryHint: nextContent.categoryHint,
            lastCommandSequence: commandSequence,
            updatedAt: FieldValue.serverTimestamp(),
          });
        });
      }

      res.status(200).json({
        roomId,
        commandSequence,
        serverTimestamp,
      });
    } catch (err) {
      logger.error('sendPlaybackCommand failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'PLAYBACK_COMMAND_FAILED',
        message: 'Oynatma komutu senkronize edilemedi.',
      });
    }
  };

  /**
   * 6. POST /sendWatchPartyMessage
   * Verified member-only live chat writer (open to both Free and Premium members).
   * Atomically checks room ACTIVE status & membership inside a Firestore transaction
   * before writing the chat message so concurrent leave/close cannot race a stale write.
   */
  const sendWatchPartyMessageHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const roomId = typeof body.roomId === 'string' ? body.roomId.trim() : '';

      if (!isValidSafeId(roomId)) {
        res.status(400).json({ error: 'INVALID_ROOM_ID' });
        return;
      }

      const msgCheck = sanitizeChatMessage(body.text);
      if (!msgCheck.ok) {
        res.status(400).json({
          error: 'INVALID_MESSAGE',
          message: msgCheck.message,
        });
        return;
      }

      const rate = await enforceRateLimit(`chat_${uid}_${roomId}`, {
        windowMs: 60 * 1000,
        maxRequests: WATCH_PARTY_CONFIG.MAX_MESSAGES_PER_MINUTE,
        minIntervalMs: WATCH_PARTY_CONFIG.MIN_MESSAGE_INTERVAL_MS,
      });
      if (!rate.allowed) {
        res.status(429).json({
          error: 'RATE_LIMITED',
          retryAfterMs: rate.retryAfterMs,
          message: 'Çok hızlı mesaj gönderiyorsunuz. Lütfen biraz bekleyin.',
        });
        return;
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
      const participantRef = roomRef
        .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
        .doc(uid);
      const msgRef = roomRef.collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_MESSAGES).doc();
      const serverTimestamp = clockMs();

      const txOutcome = await db.runTransaction(async (tx) => {
        const [roomSnap, participantSnap] = await Promise.all([
          tx.get(roomRef),
          tx.get(participantRef),
        ]);

        if (!roomSnap.exists) {
          return { status: 'NOT_FOUND' };
        }
        if (roomSnap.data()?.status !== 'ACTIVE') {
          return { status: 'CLOSED' };
        }
        if (!participantSnap.exists) {
          return { status: 'NOT_MEMBER' };
        }

        const participant = participantSnap.data() || {};
        const senderName = sanitizeDisplayName(participant.displayName, decoded);
        const senderRole = participant.role === 'HOST' ? 'HOST' : 'MEMBER';

        tx.set(msgRef, {
          roomId,
          senderUid: uid,
          senderName,
          senderRole,
          text: msgCheck.text,
          createdAt: FieldValue.serverTimestamp(),
        });

        return { status: 'OK', messageId: msgRef.id };
      });

      if (txOutcome.status === 'NOT_FOUND') {
        res.status(404).json({ error: 'ROOM_NOT_FOUND' });
        return;
      }
      if (txOutcome.status === 'CLOSED') {
        res.status(410).json({ error: 'ROOM_CLOSED' });
        return;
      }
      if (txOutcome.status === 'NOT_MEMBER') {
        res.status(403).json({
          error: 'NOT_ROOM_MEMBER',
          message: 'Mesaj göndermek için odanın aktif üyesi olmalısınız.',
        });
        return;
      }

      res.status(200).json({
        messageId: txOutcome.messageId,
        serverTimestamp,
      });
    } catch (err) {
      logger.error('sendWatchPartyMessage failed', {
        uid: decoded.uid,
        message: err?.message || String(err),
      });
      res.status(500).json({
        error: 'SEND_MESSAGE_FAILED',
        message: 'Mesaj gönderilemedi.',
      });
    }
  };

  /**
   * Executes a single claimed cleanup task using strict lease + generation fencing on
   * both RTDB and Firestore finalize/failure paths.
   */
  async function executeClaimedCleanupTask({ rtdb, taskRef, task, activeWorkerId, summary }) {
    const leaseOpts = {
      expectedLeaseOwner: activeWorkerId,
      expectedGeneration: task.taskGeneration,
      taskRef,
    };

    try {
      if (task.taskType === 'CLOSE_ROOM') {
        const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(task.roomId);
        const roomSnap = await roomRef.get();
        const roomStatus = roomSnap.exists ? roomSnap.data()?.status : null;
        if (roomSnap.exists && roomStatus !== 'CLOSING' && roomStatus !== 'CLOSED') {
          // Never close or revoke an ACTIVE (or non-closing) room from a stale task
          const retireRes = await retireStaleCleanupTaskInFirestore(taskRef, leaseOpts);
          if (retireRes.retired) {
            summary.skippedStale += 1;
          } else {
            summary.skippedLeaseLost += 1;
          }
          return;
        }
        await revokeRoomRtdbAccess(rtdb, task.roomId);
        const fin = await finalizeRoomCloseInFirestore(task.roomId, leaseOpts);
        if (fin.finalized) {
          summary.succeeded += 1;
        } else if (fin.reason === 'ROOM_ACTIVE_STALE_TASK') {
          summary.skippedStale += 1;
        } else {
          summary.skippedLeaseLost += 1;
        }
      } else if (task.taskType === 'REVOKE_MEMBER') {
        const targetVersion = Number(task.targetVersion);
        const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(task.roomId);
        const participantRef = roomRef
          .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
          .doc(task.uid);
        const memberSnap = await participantRef.get();

        if (
          memberSnap.exists &&
          Number(memberSnap.data()?.membershipVersion || 0) > targetVersion
        ) {
          // User already rejoined with a strictly newer version; retire stale task safely
          const fin = await finalizeMemberLeaveInFirestore(
            task.roomId,
            task.uid,
            targetVersion,
            leaseOpts,
          );
          if (fin.finalized) {
            summary.skippedStale += 1;
          } else {
            summary.skippedLeaseLost += 1;
          }
          return;
        }

        const revokeRes = await revokeMemberRtdbAccess(
          rtdb,
          task.roomId,
          task.uid,
          targetVersion,
        );
        const fin = await finalizeMemberLeaveInFirestore(
          task.roomId,
          task.uid,
          targetVersion,
          leaseOpts,
        );
        if (!fin.finalized) {
          summary.skippedLeaseLost += 1;
        } else if (revokeRes.outcome === 'STALE_SUPERSEDED') {
          summary.skippedStale += 1;
        } else {
          summary.succeeded += 1;
        }
      }
    } catch (taskErr) {
      summary.failed += 1;
      summary.errors.push({
        taskId: taskRef.id,
        message: taskErr?.message || String(taskErr),
      });
      logger.error('processPendingCleanupTasks failed to process task', {
        taskId: taskRef.id,
        taskType: task.taskType || null,
        roomId: task.roomId || null,
        taskGeneration: task.taskGeneration,
        attempts: task.attempts,
        message: taskErr?.message || String(taskErr),
      });
      const failureOutcome = await recordCleanupTaskFailure(
        taskRef,
        taskErr,
        {
          action: 'processPendingCleanupTasks',
          taskId: taskRef.id,
          roomId: task.roomId || null,
          uid: task.uid || null,
        },
        {
          attempts: task.attempts,
          expectedLeaseOwner: activeWorkerId,
          expectedGeneration: task.taskGeneration,
        },
      );
      if (failureOutcome.movedToDeadLetter) {
        summary.deadLettered += 1;
      } else if (failureOutcome.skippedReason) {
        summary.skippedLeaseLost += 1;
      }
    }
  }

  /**
   * Atomically claims a single PENDING cleanup task via Firestore transaction using
   * `tx.update` (NEVER `tx.set`), enforcing payload validation, retry cap (`DEAD_LETTER`),
   * lease expiry, backoff, and monotonic `taskGeneration`.
   */
  async function claimCleanupTaskInFirestore(taskRef, activeWorkerId, nowMs) {
    return db.runTransaction(async (tx) => {
      const snap = await tx.get(taskRef);
      if (!snap.exists) {
        return { outcome: 'GONE' };
      }
      const current = snap.data() || {};
      if (current.status !== 'PENDING') {
        return { outcome: 'NOT_PENDING' };
      }
      if (
        typeof current.leaseExpiresAtMs === 'number' &&
        current.leaseExpiresAtMs > nowMs
      ) {
        return { outcome: 'LOCKED' };
      }
      if (
        typeof current.nextAttemptAtMs === 'number' &&
        current.nextAttemptAtMs > nowMs
      ) {
        return { outcome: 'BACKOFF' };
      }

      if (!isValidCleanupTaskPayload(current)) {
        tx.update(taskRef, {
          status: 'DEAD_LETTER',
          leaseOwner: null,
          leaseExpiresAtMs: 0,
          nextAttemptAtMs: null,
          eligibleAtMs: null,
          deadLetteredAtMs: nowMs,
          lastError: 'INVALID_CLEANUP_TASK_PAYLOAD',
          updatedAt: FieldValue.serverTimestamp(),
        });
        return { outcome: 'INVALID_DEAD_LETTER', task: current };
      }

      const currentAttempts = Number(current.attempts || 0);
      if (currentAttempts >= WATCH_PARTY_CONFIG.CLEANUP_MAX_ATTEMPTS) {
        tx.update(taskRef, {
          status: 'DEAD_LETTER',
          leaseOwner: null,
          leaseExpiresAtMs: 0,
          nextAttemptAtMs: null,
          eligibleAtMs: null,
          deadLetteredAtMs: nowMs,
          lastError: current.lastError || 'MAX_CLEANUP_ATTEMPTS_EXCEEDED',
          updatedAt: FieldValue.serverTimestamp(),
        });
        return { outcome: 'EXHAUSTED_DEAD_LETTER', task: current };
      }

      const nextAttempts = currentAttempts + 1;
      const leaseExpiresAtMs = nowMs + WATCH_PARTY_CONFIG.CLEANUP_LEASE_TTL_MS;
      const taskGeneration =
        Number.isInteger(Number(current.taskGeneration)) && Number(current.taskGeneration) > 0
          ? Number(current.taskGeneration)
          : 1;

      tx.update(taskRef, {
        leaseOwner: activeWorkerId,
        leaseExpiresAtMs,
        eligibleAtMs: computeEligibleAtMs(current.nextAttemptAtMs, leaseExpiresAtMs),
        taskGeneration,
        attempts: nextAttempts,
        lastAttemptAtMs: nowMs,
        updatedAt: FieldValue.serverTimestamp(),
      });
      return {
        outcome: 'CLAIMED',
        task: { ...current, attempts: nextAttempts, taskGeneration },
      };
    });
  }

  /**
   * Starvation-free, idempotent, concurrency-safe durable cleanup reconciler for
   * `watch_party_cleanup_tasks`.
   *
   * Safety & cost guarantees:
   * - Single bounded composite-index query:
   *     `where('status', '==', 'PENDING').where('eligibleAtMs', '<=', nowMs).orderBy('eligibleAtMs', 'asc').limit(effectiveLimit)`
   *   Backoff and actively-leased tasks have `eligibleAtMs > nowMs`, so they NEVER fill the
   *   query window and NEVER starve ready tasks. Idle runs cost strictly 1 Firestore read,
   *   0 writes, and 0 RTDB calls.
   * - Transactional per-task lease + `taskGeneration` (`tx.update` only): concurrent runs
   *   cannot double-process, deleted tasks can NEVER be resurrected, and expired/stale workers
   *   cannot clobber newer leases or newer task generations.
   * - Bounded retries & capped exponential backoff: tasks exceeding `CLEANUP_MAX_ATTEMPTS` (12)
   *   or carrying invalid/missing required fields move to terminal `status: 'DEAD_LETTER'`
   *   with a structured `ERROR` log (`WATCH_PARTY_CLEANUP_DEAD_LETTER`).
   */
  async function processPendingCleanupTasks({
    limit = WATCH_PARTY_CONFIG.CLEANUP_BATCH_LIMIT,
    workerId = null,
  } = {}) {
    const rtdb = getRtdb();
    if (!rtdb) {
      const err = new Error('RTDB_NOT_CONFIGURED');
      logger.error('processPendingCleanupTasks aborted: RTDB is not configured');
      throw err;
    }

    const effectiveLimit = Math.max(
      1,
      Math.min(
        Math.floor(Number(limit) || WATCH_PARTY_CONFIG.CLEANUP_BATCH_LIMIT),
        WATCH_PARTY_CONFIG.CLEANUP_MAX_BATCH_LIMIT,
      ),
    );
    const activeWorkerId =
      typeof workerId === 'string' && workerId.trim()
        ? workerId.trim()
        : `reconciler_${clockMs()}_${crypto.randomBytes(6).toString('hex')}`;

    const summary = {
      processed: 0,
      claimed: 0,
      succeeded: 0,
      skippedStale: 0,
      skippedLocked: 0,
      skippedBackoff: 0,
      skippedLeaseLost: 0,
      deadLettered: 0,
      failed: 0,
      errors: [],
    };

    const queryNowMs = clockMs();
    const pendingSnap = await db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
      .where('status', '==', 'PENDING')
      .where('eligibleAtMs', '<=', queryNowMs)
      .orderBy('eligibleAtMs', 'asc')
      .limit(effectiveLimit)
      .get();

    const docs = Array.isArray(pendingSnap?.docs) ? pendingSnap.docs : [];
    if (docs.length === 0) {
      return summary;
    }

    for (const taskDoc of docs) {
      summary.processed += 1;
      const initialTask = taskDoc.data() || {};
      const nowMs = clockMs();

      // Defensive fast-path pre-checks if a task became locked/backed off right after query
      if (
        typeof initialTask.leaseExpiresAtMs === 'number' &&
        initialTask.leaseExpiresAtMs > nowMs
      ) {
        summary.skippedLocked += 1;
        continue;
      }
      if (
        typeof initialTask.nextAttemptAtMs === 'number' &&
        initialTask.nextAttemptAtMs > nowMs
      ) {
        summary.skippedBackoff += 1;
        continue;
      }

      const taskRef = db
        .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
        .doc(taskDoc.id);

      let claimResult;
      try {
        claimResult = await claimCleanupTaskInFirestore(taskRef, activeWorkerId, nowMs);
      } catch (claimErr) {
        summary.failed += 1;
        summary.errors.push({
          taskId: taskDoc.id,
          message: claimErr?.message || String(claimErr),
        });
        logger.error('processPendingCleanupTasks failed to claim task lease', {
          taskId: taskDoc.id,
          message: claimErr?.message || String(claimErr),
        });
        continue;
      }

      if (claimResult.outcome === 'GONE' || claimResult.outcome === 'NOT_PENDING') {
        continue;
      }
      if (claimResult.outcome === 'LOCKED') {
        summary.skippedLocked += 1;
        continue;
      }
      if (claimResult.outcome === 'BACKOFF') {
        summary.skippedBackoff += 1;
        continue;
      }
      if (claimResult.outcome === 'INVALID_DEAD_LETTER') {
        summary.deadLettered += 1;
        emitDeadLetterErrorLog({
          taskId: taskDoc.id,
          taskPath: taskRef.path,
          taskType: claimResult.task?.taskType || null,
          roomId: claimResult.task?.roomId || null,
          uid: claimResult.task?.uid || null,
          targetVersion: claimResult.task?.targetVersion ?? null,
          taskGeneration: claimResult.task?.taskGeneration ?? null,
          attempts: Number(claimResult.task?.attempts || 0),
          reason: 'INVALID_TASK_PAYLOAD',
          lastError: 'INVALID_CLEANUP_TASK_PAYLOAD',
          deadLetteredAtMs: nowMs,
        });
        continue;
      }
      if (claimResult.outcome === 'EXHAUSTED_DEAD_LETTER') {
        summary.deadLettered += 1;
        emitDeadLetterErrorLog({
          taskId: taskDoc.id,
          taskPath: taskRef.path,
          taskType: claimResult.task?.taskType || null,
          roomId: claimResult.task?.roomId || null,
          uid: claimResult.task?.uid || null,
          targetVersion: claimResult.task?.targetVersion ?? null,
          taskGeneration: claimResult.task?.taskGeneration ?? null,
          attempts: Number(claimResult.task?.attempts || 0),
          reason: 'MAX_ATTEMPTS_EXCEEDED',
          lastError: claimResult.task?.lastError || 'MAX_CLEANUP_ATTEMPTS_EXCEEDED',
          deadLetteredAtMs: nowMs,
        });
        continue;
      }

      summary.claimed += 1;
      await executeClaimedCleanupTask({
        rtdb,
        taskRef,
        task: claimResult.task,
        activeWorkerId,
        summary,
      });
    }

    return summary;
  }

  /**
   * Bounded, idempotent migration/compatibility helper for any pre-schema `PENDING` tasks
   * missing `eligibleAtMs` or `taskGeneration`. Strictly capped to `CLEANUP_MAX_BATCH_LIMIT`
   * (no unbounded pagination). Invalid payloads are moved to `DEAD_LETTER` with ERROR logs.
   */
  async function backfillLegacyCleanupTasks({
    limit = WATCH_PARTY_CONFIG.CLEANUP_BATCH_LIMIT,
  } = {}) {
    const effectiveLimit = Math.max(
      1,
      Math.min(
        Math.floor(Number(limit) || WATCH_PARTY_CONFIG.CLEANUP_BATCH_LIMIT),
        WATCH_PARTY_CONFIG.CLEANUP_MAX_BATCH_LIMIT,
      ),
    );
    const snap = await db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
      .where('status', '==', 'PENDING')
      .limit(effectiveLimit)
      .get();

    const docs = Array.isArray(snap?.docs) ? snap.docs : [];
    const result = {
      scanned: docs.length,
      backfilled: 0,
      alreadyCompliant: 0,
      deadLettered: 0,
    };

    for (const taskDoc of docs) {
      const taskRef = db
        .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
        .doc(taskDoc.id);
      const nowMs = clockMs();

      const txOutcome = await db.runTransaction(async (tx) => {
        const fresh = await tx.get(taskRef);
        if (!fresh.exists) return { outcome: 'GONE' };
        const data = fresh.data() || {};
        if (data.status !== 'PENDING') return { outcome: 'SKIP' };

        if (!isValidCleanupTaskPayload(data)) {
          tx.update(taskRef, {
            status: 'DEAD_LETTER',
            leaseOwner: null,
            leaseExpiresAtMs: 0,
            nextAttemptAtMs: null,
            eligibleAtMs: null,
            deadLetteredAtMs: nowMs,
            lastError: 'INVALID_CLEANUP_TASK_PAYLOAD',
            updatedAt: FieldValue.serverTimestamp(),
          });
          return { outcome: 'DEAD_LETTER', data };
        }

        const hasEligibleAtMs =
          typeof data.eligibleAtMs === 'number' && Number.isFinite(data.eligibleAtMs);
        const hasTaskGeneration =
          Number.isInteger(Number(data.taskGeneration)) && Number(data.taskGeneration) > 0;
        if (hasEligibleAtMs && hasTaskGeneration) {
          return { outcome: 'ALREADY_COMPLIANT' };
        }

        const nextEligibleAtMs = hasEligibleAtMs
          ? data.eligibleAtMs
          : computeEligibleAtMs(data.nextAttemptAtMs, data.leaseExpiresAtMs);
        const nextGeneration = hasTaskGeneration ? Number(data.taskGeneration) : 1;

        tx.update(taskRef, {
          eligibleAtMs: nextEligibleAtMs,
          taskGeneration: nextGeneration,
          updatedAt: FieldValue.serverTimestamp(),
        });
        return { outcome: 'BACKFILLED' };
      });

      if (txOutcome.outcome === 'BACKFILLED') {
        result.backfilled += 1;
      } else if (txOutcome.outcome === 'ALREADY_COMPLIANT') {
        result.alreadyCompliant += 1;
      } else if (txOutcome.outcome === 'DEAD_LETTER') {
        result.deadLettered += 1;
        emitDeadLetterErrorLog({
          taskId: taskDoc.id,
          taskPath: taskRef.path,
          taskType: txOutcome.data?.taskType || null,
          roomId: txOutcome.data?.roomId || null,
          uid: txOutcome.data?.uid || null,
          targetVersion: txOutcome.data?.targetVersion ?? null,
          taskGeneration: txOutcome.data?.taskGeneration ?? null,
          attempts: Number(txOutcome.data?.attempts || 0),
          reason: 'INVALID_TASK_PAYLOAD',
          lastError: 'INVALID_CLEANUP_TASK_PAYLOAD',
          deadLetteredAtMs: nowMs,
        });
      }
    }

    return result;
  }

  /**
   * Admin-only manual reprocessing procedure for `DEAD_LETTER` cleanup tasks.
   * NEVER exposed as a public HTTP Cloud Function — intended exclusively for authenticated
   * Admin SDK operator runs after resolving the root cause (e.g. RTDB outage/IAM fix).
   *
   * Enforces mandatory live-state guards BEFORE re-arming:
   * - Rejects non-DEAD_LETTER or malformed tasks.
   * - Refuses to close an `ACTIVE` room (retires obsolete DEAD_LETTER task safely).
   * - Refuses to revoke a member who already rejoined with `membershipVersion > targetVersion`.
   * - Monotonically bumps `taskGeneration`, resets `attempts` to 0 (single manual reset, NO
   *   automatic infinite retries), records operator audit metadata, and optionally executes
   *   the single task immediately under normal lease + generation protection.
   */
  async function reprocessDeadLetterCleanupTask({
    taskId,
    operatorId,
    executeImmediately = false,
  } = {}) {
    if (!isValidSafeId(taskId)) {
      throw new Error('INVALID_TASK_ID');
    }
    if (typeof operatorId !== 'string' || !operatorId.trim() || operatorId.trim().length > 128) {
      throw new Error('INVALID_OPERATOR_ID');
    }
    const cleanOperatorId = operatorId.trim();
    const taskRef = db
      .collection(WATCH_PARTY_CONFIG.COLLECTION_CLEANUP_TASKS)
      .doc(taskId);
    const nowMs = clockMs();

    const prep = await db.runTransaction(async (tx) => {
      const taskSnap = await tx.get(taskRef);
      if (!taskSnap.exists) {
        return { outcome: 'NOT_FOUND' };
      }
      const task = taskSnap.data() || {};
      if (task.status !== 'DEAD_LETTER') {
        return { outcome: 'NOT_DEAD_LETTER', currentStatus: task.status || null };
      }
      if (!isValidCleanupTaskPayload(task)) {
        return { outcome: 'INVALID_PAYLOAD' };
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(task.roomId);
      const roomSnap = await tx.get(roomRef);

      if (task.taskType === 'CLOSE_ROOM') {
        if (
          roomSnap.exists &&
          roomSnap.data()?.status !== 'CLOSING' &&
          roomSnap.data()?.status !== 'CLOSED'
        ) {
          // Active room MUST NEVER be closed by a stale DEAD_LETTER task
          tx.delete(taskRef);
          return { outcome: 'SKIPPED_ACTIVE_ROOM', rearmed: false };
        }
      } else if (task.taskType === 'REVOKE_MEMBER') {
        const targetVersion = Number(task.targetVersion);
        const participantRef = roomRef
          .collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_PARTICIPANTS)
          .doc(task.uid);
        const memberSnap = await tx.get(participantRef);

        if (
          memberSnap.exists &&
          Number(memberSnap.data()?.membershipVersion || 0) > targetVersion
        ) {
          // Member already rejoined with a higher version; retire obsolete DEAD_LETTER task
          if (roomSnap.exists) {
            const pending = { ...(roomSnap.data()?.rtdbCleanupPending || {}) };
            const storedVal = pending[task.uid];
            const storedVersion =
              typeof storedVal === 'number' ? storedVal : storedVal === true ? 0 : null;
            if (storedVersion !== null && storedVersion <= targetVersion) {
              delete pending[task.uid];
              tx.update(roomRef, {
                rtdbCleanupPending: pending,
                updatedAt: FieldValue.serverTimestamp(),
              });
            }
          }
          tx.delete(taskRef);
          return { outcome: 'SKIPPED_SUPERSEDED_MEMBER', rearmed: false };
        }
      }

      const roomSeq = roomSnap.exists ? Number(roomSnap.data()?.cleanupGenerationSeq || 0) : 0;
      const nextGeneration = Math.max(roomSeq, Number(task.taskGeneration || 0)) + 1;
      const nextReprocessCount = Number(task.reprocessCount || 0) + 1;

      if (roomSnap.exists) {
        tx.update(roomRef, {
          cleanupGenerationSeq: nextGeneration,
          updatedAt: FieldValue.serverTimestamp(),
        });
      }

      tx.update(taskRef, {
        status: 'PENDING',
        taskGeneration: nextGeneration,
        attempts: 0,
        leaseOwner: null,
        leaseExpiresAtMs: 0,
        nextAttemptAtMs: 0,
        eligibleAtMs: nowMs,
        deadLetteredAtMs: null,
        lastError: null,
        reprocessedBy: cleanOperatorId,
        reprocessedAtMs: nowMs,
        reprocessCount: nextReprocessCount,
        updatedAt: FieldValue.serverTimestamp(),
      });

      return {
        outcome: 'REARMED',
        rearmed: true,
        taskGeneration: nextGeneration,
        reprocessCount: nextReprocessCount,
        taskType: task.taskType,
        roomId: task.roomId,
        uid: task.uid || null,
      };
    });

    logger.info('WATCH_PARTY_CLEANUP_DEAD_LETTER_REPROCESSED', {
      taskId,
      operatorId: cleanOperatorId,
      outcome: prep.outcome,
      rearmed: Boolean(prep.rearmed),
      taskGeneration: prep.taskGeneration || null,
      executeImmediately: Boolean(executeImmediately),
    });

    if (!prep.rearmed || !executeImmediately) {
      return prep;
    }

    const rtdb = getRtdb();
    if (!rtdb) {
      throw new Error('RTDB_NOT_CONFIGURED');
    }

    const activeWorkerId = `admin_reprocess_${cleanOperatorId}_${nowMs}_${crypto.randomBytes(4).toString('hex')}`;
    const summary = {
      processed: 1,
      claimed: 0,
      succeeded: 0,
      skippedStale: 0,
      skippedLocked: 0,
      skippedBackoff: 0,
      skippedLeaseLost: 0,
      deadLettered: 0,
      failed: 0,
      errors: [],
    };
    const claimResult = await claimCleanupTaskInFirestore(taskRef, activeWorkerId, clockMs());
    if (claimResult.outcome === 'CLAIMED') {
      summary.claimed = 1;
      await executeClaimedCleanupTask({
        rtdb,
        taskRef,
        task: claimResult.task,
        activeWorkerId,
        summary,
      });
    }
    return {
      ...prep,
      executionSummary: summary,
    };
  }

  return {
    createWatchPartyRoom: createWatchPartyRoomHandler,
    joinWatchPartyRoom: joinWatchPartyRoomHandler,
    leaveWatchPartyRoom: leaveWatchPartyRoomHandler,
    closeWatchPartyRoom: closeWatchPartyRoomHandler,
    sendPlaybackCommand: sendPlaybackCommandHandler,
    sendWatchPartyMessage: sendWatchPartyMessageHandler,
    processPendingCleanupTasks,
    backfillLegacyCleanupTasks,
    reprocessDeadLetterCleanupTask,
  };
}

function createWatchPartyFunctions({ admin, db, rtdbUrl = WATCH_PARTY_RTDB_URL }) {
  const { onRequest } = require('firebase-functions/v2/https');
  const { onSchedule } = require('firebase-functions/v2/scheduler');
  const logger = require('firebase-functions/logger');
  const handlers = createWatchPartyHandlers({ admin, db, rtdbUrl });
  const endpointOpts = {
    region: 'us-central1',
    timeoutSeconds: 20,
    memory: '256MiB',
  };
  const cleanupScheduleOpts = {
    schedule: WATCH_PARTY_CONFIG.CLEANUP_SCHEDULE,
    region: 'us-central1',
    timeoutSeconds: 60,
    memory: '256MiB',
    maxInstances: 1,
    retryCount: 0,
  };

  return {
    createWatchPartyRoom: onRequest(endpointOpts, handlers.createWatchPartyRoom),
    joinWatchPartyRoom: onRequest(endpointOpts, handlers.joinWatchPartyRoom),
    leaveWatchPartyRoom: onRequest(endpointOpts, handlers.leaveWatchPartyRoom),
    closeWatchPartyRoom: onRequest(endpointOpts, handlers.closeWatchPartyRoom),
    sendPlaybackCommand: onRequest(endpointOpts, handlers.sendPlaybackCommand),
    sendWatchPartyMessage: onRequest(endpointOpts, handlers.sendWatchPartyMessage),
    reconcileWatchPartyCleanup: onSchedule(cleanupScheduleOpts, async () => {
      const summary = await handlers.processPendingCleanupTasks({
        limit: WATCH_PARTY_CONFIG.CLEANUP_BATCH_LIMIT,
      });
      if (
        summary.processed > 0 ||
        summary.failed > 0 ||
        summary.deadLettered > 0 ||
        summary.skippedLeaseLost > 0
      ) {
        logger.info('reconcileWatchPartyCleanup run completed', summary);
      }
    }),
  };
}

module.exports = {
  WATCH_PARTY_RTDB_URL,
  WATCH_PARTY_CONFIG,
  ALLOWED_ACTIONS,
  generateRoomCode,
  normalizeRoomCode,
  isValidRoomCode,
  isValidSafeId,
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
  createWatchPartyFunctions,
};
