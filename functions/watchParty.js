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
  SUBCOLLECTION_PARTICIPANTS: 'participants',
  SUBCOLLECTION_MESSAGES: 'messages',
  RTDB_ROOT: 'watch_party_rtdb',
  RTDB_ROOMS: 'rooms',
});

const ALLOWED_CONTENT_TYPES = new Set(['LIVE_TV', 'VOD']);
const ALLOWED_ACTIONS = new Set([
  'PLAY',
  'PAUSE',
  'SEEK',
  'RESUME',
  'CONTENT_CHANGE',
  'LEAVE_ROOM',
]);
const FORBIDDEN_URL_REGEX = /https?:\/\/|rtsp:\/\/|rtmp:\/\//i;
const SAFE_ID_REGEX = /^[A-Za-z0-9_-]{1,128}$/;
const VALID_ROOM_CODE_REGEX = /^[A-Z0-9]{6}$/;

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
  return candidate
    .replace(/[\u0000-\u001F\u007F]/g, '')
    .trim()
    .slice(0, WATCH_PARTY_CONFIG.MAX_DISPLAY_NAME_LENGTH) || 'İzleyici';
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

    if (decodedToken?.firebase?.sign_in_provider === 'anonymous') {
      res.status(401).json({
        error: 'UNAUTHENTICATED',
        message: 'Anonim oturumlar Birlikte İzle için kullanılamaz. Google hesabınızla giriş yapın.',
      });
      return null;
    }

    return decodedToken;
  }

  async function enforceRateLimit(limitKey, options) {
    const ref = db.collection(WATCH_PARTY_CONFIG.COLLECTION_RATE_LIMITS).doc(limitKey);
    const nowMs = Date.now();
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
    const nowMs = Date.now();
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
    await ref.delete().catch(() => {});
  }

  /**
   * 1. POST /createWatchPartyRoom
   * Creates a private room (max 10 participants) with a collision-checked 6-char room code,
   * writes Firestore room/participant/code docs atomically, and mirrors membership & initial
   * playbackState to RTDB (with Firestore rollback if the RTDB write fails).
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
            createdAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          });

          tx.set(participantRef, {
            displayName,
            role: 'HOST',
            isConnected: true,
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

      const serverTimestamp = Date.now();
      const initialAction = isPlaying ? 'PLAY' : 'PAUSE';
      const roomRtdbRef = rtdbRoomRef(rtdb, createdRoomId);
      const initialEventRef = roomRtdbRef.child('synchronizationEvents').push();

      try {
        await roomRtdbRef.set({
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
        }
        throw rtdbErr;
      }

      logger.info('WatchParty room created', {
        roomId: createdRoomId,
        hostId: uid,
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
   * Validates 6-char room code, enforces brute-force lockout and 10-participant capacity,
   * adds member to Firestore participants subcollection, and mirrors membership to RTDB.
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
        const existingMember = await tx.get(participantRef);

        if (existingMember.exists) {
          tx.set(
            participantRef,
            {
              displayName,
              isConnected: true,
              lastActiveAt: FieldValue.serverTimestamp(),
            },
            { merge: true },
          );
          return {
            status: 'OK',
            roomId,
            roomData,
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
          joinedAt: FieldValue.serverTimestamp(),
          lastActiveAt: FieldValue.serverTimestamp(),
        });
        tx.update(roomRef, {
          participantCount: nextCount,
          updatedAt: FieldValue.serverTimestamp(),
        });

        return {
          status: 'OK',
          roomId,
          roomData,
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

      await clearJoinFailures(uid);
      // Mirror verified room membership into RTDB for RTDB Security Rules authorization
      await rtdbRoomRef(rtdb, txOutcome.roomId).child('members').child(uid).set(true);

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
   * Strictly verifies active membership or host ownership before modifying Firestore/RTDB.
   * Non-members receive 403 NOT_ROOM_MEMBER without any Firestore or RTDB mutation.
   * If caller is host or last participant, closes the room cleanly and releases the room code.
   */
  const leaveWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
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

      const outcome = await db.runTransaction(async (tx) => {
        const roomSnap = await tx.get(roomRef);
        if (!roomSnap.exists) {
          return { status: 'NOT_FOUND', roomClosed: false, roomCode: null };
        }

        const roomData = roomSnap.data();
        const memberSnap = await tx.get(participantRef);
        const isHost = roomData.hostId === uid;

        if (!memberSnap.exists && !isHost) {
          return { status: 'NOT_MEMBER', roomClosed: false, roomCode: null };
        }

        const currentCount = Number(roomData.participantCount || 0);
        const nextCount = memberSnap.exists ? Math.max(0, currentCount - 1) : currentCount;

        if (memberSnap.exists) {
          tx.delete(participantRef);
        }

        const shouldClose = isHost || nextCount === 0;
        if (shouldClose && roomData.status === 'ACTIVE') {
          tx.update(roomRef, {
            status: 'CLOSED',
            participantCount: nextCount,
            closedAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          });
          if (roomData.roomCode) {
            const codeRef = db
              .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
              .doc(roomData.roomCode);
            tx.delete(codeRef);
          }
        } else if (roomData.status === 'ACTIVE') {
          tx.update(roomRef, {
            participantCount: nextCount,
            updatedAt: FieldValue.serverTimestamp(),
          });
        }

        return { status: 'OK', roomClosed: shouldClose, roomCode: roomData.roomCode || null };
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

      if (rtdb) {
        const roomRtdb = rtdbRoomRef(rtdb, roomId);
        if (outcome.roomClosed) {
          await roomRtdb.remove();
        } else {
          await roomRtdb.update({
            [`members/${uid}`]: null,
            [`presence/${uid}`]: null,
            [`connectionStatus/${uid}`]: null,
          });
        }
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
   * Host-only endpoint that terminates the room, releases the room code, and wipes RTDB state.
   */
  const closeWatchPartyRoomHandler = async (req, res) => {
    const decoded = await verifyRequestAuthAndAppCheck(req, res);
    if (!decoded) return;

    const rtdb = getRtdb();
    try {
      const uid = decoded.uid;
      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const roomId = typeof body.roomId === 'string' ? body.roomId.trim() : '';

      if (!isValidSafeId(roomId)) {
        res.status(400).json({ error: 'INVALID_ROOM_ID' });
        return;
      }

      const roomRef = db.collection(WATCH_PARTY_CONFIG.COLLECTION_ROOMS).doc(roomId);
      const outcome = await db.runTransaction(async (tx) => {
        const roomSnap = await tx.get(roomRef);
        if (!roomSnap.exists) return { status: 'NOT_FOUND' };
        const roomData = roomSnap.data();
        if (roomData.hostId !== uid) return { status: 'FORBIDDEN' };

        tx.update(roomRef, {
          status: 'CLOSED',
          closedAt: FieldValue.serverTimestamp(),
          updatedAt: FieldValue.serverTimestamp(),
        });

        if (roomData.roomCode) {
          const codeRef = db
            .collection(WATCH_PARTY_CONFIG.COLLECTION_ROOM_CODES)
            .doc(roomData.roomCode);
          tx.delete(codeRef);
        }
        return { status: 'OK' };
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

      if (rtdb) {
        await rtdbRoomRef(rtdb, roomId).remove();
      }

      res.status(200).json({ ok: true });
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
   * Strictly host-only playback command writer.
   * Atomically increments `commandSequence` in RTDB `playbackState`, stamps serverTimestamp,
   * appends an event to `synchronizationEvents`, and updates Firestore metadata on CONTENT_CHANGE.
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
      const serverTimestamp = Date.now();

      const roomRtdb = rtdbRoomRef(rtdb, roomId);
      const playbackRef = roomRtdb.child('playbackState');

      const txResult = await playbackRef.transaction((current) => {
        const prevSeq = Number(current?.commandSequence || 0);
        return {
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
          commandSequence: prevSeq + 1,
          hostId: uid,
          action,
        };
      });

      const finalState = txResult.snapshot.val();
      const commandSequence = Number(finalState?.commandSequence || 1);

      const eventsRef = roomRtdb.child('synchronizationEvents');
      await eventsRef.push({
        roomId,
        action,
        commandSequence,
        actorUid: uid,
        targetPositionMs: playbackPosition,
        liveOffsetMs: liveOffset,
        playbackSpeed,
        contentId: nextContent.contentId,
        contentTitle: nextContent.contentTitle,
        serverTimestamp,
      });

      // Prune old sync events best-effort so RTDB node stays small
      eventsRef
        .orderByChild('commandSequence')
        .once('value')
        .then((snap) => {
          const total = snap.numChildren();
          if (total <= WATCH_PARTY_CONFIG.MAX_SYNC_EVENTS_RETAINED) return null;
          const updates = {};
          let toDelete = total - WATCH_PARTY_CONFIG.MAX_SYNC_EVENTS_RETAINED;
          snap.forEach((child) => {
            if (toDelete > 0) {
              updates[child.key] = null;
              toDelete -= 1;
            }
          });
          return eventsRef.update(updates);
        })
        .catch(() => {});

      if (action === 'CONTENT_CHANGE') {
        await roomRef.update({
          contentId: nextContent.contentId,
          contentType: nextContent.contentType,
          contentTitle: nextContent.contentTitle,
          normalizedTitle: nextContent.normalizedTitle,
          tvgId: nextContent.tvgId,
          categoryHint: nextContent.categoryHint,
          updatedAt: FieldValue.serverTimestamp(),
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
   * Verified member-only live chat writer with sanitization and rate limiting.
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

      const [roomSnap, participantSnap] = await Promise.all([
        roomRef.get(),
        participantRef.get(),
      ]);

      if (!roomSnap.exists) {
        res.status(404).json({ error: 'ROOM_NOT_FOUND' });
        return;
      }
      if (roomSnap.data()?.status !== 'ACTIVE') {
        res.status(410).json({ error: 'ROOM_CLOSED' });
        return;
      }
      if (!participantSnap.exists) {
        res.status(403).json({
          error: 'NOT_ROOM_MEMBER',
          message: 'Mesaj göndermek için odanın aktif üyesi olmalısınız.',
        });
        return;
      }

      const participant = participantSnap.data() || {};
      const senderName = sanitizeDisplayName(participant.displayName, decoded);
      const senderRole = participant.role === 'HOST' ? 'HOST' : 'MEMBER';

      const msgRef = roomRef.collection(WATCH_PARTY_CONFIG.SUBCOLLECTION_MESSAGES).doc();
      const serverTimestamp = Date.now();
      await msgRef.set({
        roomId,
        senderUid: uid,
        senderName,
        senderRole,
        text: msgCheck.text,
        createdAt: FieldValue.serverTimestamp(),
      });

      res.status(200).json({
        messageId: msgRef.id,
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

  return {
    createWatchPartyRoom: createWatchPartyRoomHandler,
    joinWatchPartyRoom: joinWatchPartyRoomHandler,
    leaveWatchPartyRoom: leaveWatchPartyRoomHandler,
    closeWatchPartyRoom: closeWatchPartyRoomHandler,
    sendPlaybackCommand: sendPlaybackCommandHandler,
    sendWatchPartyMessage: sendWatchPartyMessageHandler,
  };
}

function createWatchPartyFunctions({ admin, db, rtdbUrl = WATCH_PARTY_RTDB_URL }) {
  const { onRequest } = require('firebase-functions/v2/https');
  const handlers = createWatchPartyHandlers({ admin, db, rtdbUrl });
  const endpointOpts = {
    region: 'us-central1',
    timeoutSeconds: 20,
    memory: '256MiB',
  };

  return {
    createWatchPartyRoom: onRequest(endpointOpts, handlers.createWatchPartyRoom),
    joinWatchPartyRoom: onRequest(endpointOpts, handlers.joinWatchPartyRoom),
    leaveWatchPartyRoom: onRequest(endpointOpts, handlers.leaveWatchPartyRoom),
    closeWatchPartyRoom: onRequest(endpointOpts, handlers.closeWatchPartyRoom),
    sendPlaybackCommand: onRequest(endpointOpts, handlers.sendPlaybackCommand),
    sendWatchPartyMessage: onRequest(endpointOpts, handlers.sendWatchPartyMessage),
  };
}

module.exports = {
  WATCH_PARTY_RTDB_URL,
  WATCH_PARTY_CONFIG,
  generateRoomCode,
  normalizeRoomCode,
  isValidRoomCode,
  isValidSafeId,
  clampPlaybackSpeed,
  sanitizeContentPayload,
  sanitizeChatMessage,
  evaluateRateLimitWindow,
  createWatchPartyHandlers,
  createWatchPartyFunctions,
};
