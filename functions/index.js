'use strict';

const crypto = require('node:crypto');
const admin = require('firebase-admin');
const { getFirestore, FieldValue } = require('firebase-admin/firestore');
const { onRequest } = require('firebase-functions/v2/https');
const { onMessagePublished } = require('firebase-functions/v2/pubsub');
const { defineSecret } = require('firebase-functions/params');
const logger = require('firebase-functions/logger');
const { google } = require('googleapis');

admin.initializeApp();

const PACKAGE_NAME = 'com.aistudio.soykenplay.txvqen';
const SUBSCRIPTION_PRODUCT_ID = 'soyken_premium';
const ALLOWED_BASE_PLANS = new Set(['monthly', 'yearly']);
const FIRESTORE_DATABASE_ID =
  process.env.FIRESTORE_DATABASE_ID ||
  'ai-studio-android-soykenpl-53c6cd02-d945-4e02-aa9f-5926a37a6c5f';
const RTDN_TOPIC_NAME = process.env.PLAY_RTDN_TOPIC || 'play-rtdn-soyken-play';

// Stored exclusively in Google Cloud Secret Manager (NEVER embedded in Android APK).
// Set via: firebase functions:secrets:set PLAY_SERVICE_ACCOUNT_JSON
const playServiceAccountJson = defineSecret('PLAY_SERVICE_ACCOUNT_JSON');

const db = getFirestore(admin.app(), FIRESTORE_DATABASE_ID);

function hashPurchaseToken(purchaseToken) {
  return crypto.createHash('sha256').update(purchaseToken).digest('hex');
}

function createAndroidPublisherClient(secretRawValue) {
  if (!secretRawValue || !secretRawValue.trim()) {
    throw new Error('PLAY_SERVICE_ACCOUNT_JSON secret is not configured.');
  }
  const credentials = JSON.parse(secretRawValue);
  const auth = new google.auth.GoogleAuth({
    credentials,
    scopes: ['https://www.googleapis.com/auth/androidpublisher'],
  });
  return google.androidpublisher({ version: 'v3', auth });
}

function extractSafeServiceAccountEmail() {
  try {
    const raw = playServiceAccountJson.value();
    const parsed = JSON.parse(raw || '{}');
    return typeof parsed?.client_email === 'string' ? parsed.client_email : null;
  } catch {
    return null;
  }
}

function sanitizeSafeUpstreamText(value, maxLength = 160) {
  if (typeof value !== 'string') {
    return null;
  }
  const cleaned = value
    .replace(/-----BEGIN [^-]+-----[\s\S]*?-----END [^-]+-----/gi, '[REDACTED_KEY]')
    .replace(/Bearer\s+[A-Za-z0-9\-._~+/]+=*/gi, 'Bearer [REDACTED]')
    .replace(/https?:\/\/\S+/gi, '[REDACTED_URL]')
    .replace(/\/tokens\/[^\s/?#]+/gi, '/tokens/[REDACTED]')
    .replace(/[A-Za-z0-9+/_-]{48,}/g, '[REDACTED_TOKEN]')
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!cleaned) {
    return null;
  }
  return cleaned.length > maxLength ? `${cleaned.slice(0, maxLength)}...` : cleaned;
}

function extractSafeUpstreamError(err) {
  const upstreamError = err?.response?.data?.error;
  const firstReason = Array.isArray(upstreamError?.errors)
    ? upstreamError.errors[0]
    : null;
  const upstreamStatus =
    typeof err?.response?.status === 'number'
      ? err.response.status
      : typeof err?.status === 'number'
        ? err.status
        : typeof err?.code === 'number'
          ? err.code
          : null;
  const rawErrorCode =
    typeof err?.code === 'number'
      ? err.code
      : typeof err?.code === 'string'
        ? sanitizeSafeUpstreamText(err.code, 64)
        : null;
  const rawUpstreamMessage =
    typeof upstreamError?.message === 'string'
      ? upstreamError.message
      : typeof firstReason?.message === 'string'
        ? firstReason.message
        : null;
  return {
    upstreamStatus,
    upstreamErrorCode: rawErrorCode,
    upstreamDomain: sanitizeSafeUpstreamText(firstReason?.domain, 64),
    upstreamReason: sanitizeSafeUpstreamText(
      firstReason?.reason || upstreamError?.status,
      64,
    ),
    errorDetail: sanitizeSafeUpstreamText(rawUpstreamMessage, 160),
  };
}

function parseSubscriptionV2Response(subscriptionV2) {
  const subscriptionState =
    subscriptionV2.subscriptionState || 'SUBSCRIPTION_STATE_UNSPECIFIED';
  const lineItems = Array.isArray(subscriptionV2.lineItems)
    ? subscriptionV2.lineItems
    : [];

  const matchedItem =
    lineItems.find((item) => item.productId === SUBSCRIPTION_PRODUCT_ID) ||
    lineItems[0] ||
    null;

  const productId = matchedItem?.productId || SUBSCRIPTION_PRODUCT_ID;
  const basePlanId = matchedItem?.offerDetails?.basePlanId || '';
  const expiryTimeIso = matchedItem?.expiryTime || null;
  const expiryTimeMillis = expiryTimeIso ? Date.parse(expiryTimeIso) || 0 : 0;
  const autoRenewing = Boolean(matchedItem?.autoRenewingPlan?.autoRenewEnabled);
  const acknowledgementState =
    subscriptionV2.acknowledgementState || 'ACKNOWLEDGEMENT_STATE_UNSPECIFIED';
  const orderId = subscriptionV2.latestOrderId || '';
  const obfuscatedExternalAccountId =
    subscriptionV2.externalAccountIdentifiers?.obfuscatedExternalAccountId || '';

  const nowMs = Date.now();
  const isUnexpired = expiryTimeMillis > nowMs;

  // Subscriptions V2 active states:
  // - SUBSCRIPTION_STATE_ACTIVE: paid & active
  // - SUBSCRIPTION_STATE_IN_GRACE_PERIOD: payment retry in progress; user retains access
  // - SUBSCRIPTION_STATE_CANCELED: auto-renew turned off, user retains access until expiryTime
  const isEntitled =
    productId === SUBSCRIPTION_PRODUCT_ID &&
    (subscriptionState === 'SUBSCRIPTION_STATE_ACTIVE' ||
      subscriptionState === 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD' ||
      (subscriptionState === 'SUBSCRIPTION_STATE_CANCELED' && isUnexpired));

  return {
    active: isEntitled,
    subscriptionState,
    productId,
    basePlanId: ALLOWED_BASE_PLANS.has(basePlanId) ? basePlanId : basePlanId,
    expiryTimeMillis,
    autoRenewing,
    acknowledgementState,
    orderId,
    obfuscatedExternalAccountId,
  };
}

async function verifyAndPersistSubscription({
  uid,
  purchaseToken,
  publisher,
  source,
  onStep = () => {},
}) {
  onStep('play_subscriptionsv2_get');
  const response = await publisher.purchases.subscriptionsv2.get({
    packageName: PACKAGE_NAME,
    token: purchaseToken,
  });

  const parsed = parseSubscriptionV2Response(response.data || {});

  // Acknowledge server-side if active/grace/canceled and not yet acknowledged.
  if (
    parsed.active &&
    parsed.acknowledgementState !== 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED'
  ) {
    onStep('play_subscriptions_acknowledge');
    try {
      await publisher.purchases.subscriptions.acknowledge({
        packageName: PACKAGE_NAME,
        subscriptionId: parsed.productId,
        token: purchaseToken,
        requestBody: {
          developerPayload: `soyken_play:${uid}:${source}`,
        },
      });
      logger.info('Acknowledged subscription server-side', {
        uid,
        productId: parsed.productId,
        basePlanId: parsed.basePlanId,
      });
    } catch (ackErr) {
      const upstream = extractSafeUpstreamError(ackErr);
      logger.error('Failed to acknowledge subscription', {
        uid,
        packageName: PACKAGE_NAME,
        productId: parsed.productId,
        upstreamStatus: upstream.upstreamStatus,
        upstreamErrorCode: upstream.upstreamErrorCode,
        upstreamDomain: upstream.upstreamDomain,
        upstreamReason: upstream.upstreamReason,
        errorDetail: upstream.errorDetail,
      });
      throw ackErr;
    }
  }

  onStep('firestore_batch_commit');
  const tokenHash = hashPurchaseToken(purchaseToken);
  const entitlementRef = db
    .collection('users')
    .doc(uid)
    .collection('entitlements')
    .doc('premium');
  const tokenMapRef = db.collection('play_purchase_tokens').doc(tokenHash);

  const entitlementPayload = {
    active: parsed.active,
    subscriptionState: parsed.subscriptionState,
    productId: parsed.productId,
    basePlanId: parsed.basePlanId,
    expiryTimeMillis: parsed.expiryTimeMillis,
    autoRenewing: parsed.autoRenewing,
    orderId: parsed.orderId,
    verifiedAt: FieldValue.serverTimestamp(),
    updatedAt: FieldValue.serverTimestamp(),
  };

  const batch = db.batch();
  batch.set(entitlementRef, entitlementPayload, { merge: true });
  batch.set(
    tokenMapRef,
    {
      uid,
      productId: parsed.productId,
      basePlanId: parsed.basePlanId,
      updatedAt: FieldValue.serverTimestamp(),
    },
    { merge: true },
  );
  await batch.commit();

  return parsed;
}

/**
 * HTTPS endpoint invoked by the Soyken Play Android app after a Google Play Billing purchase
 * or when restoring/re-verifying an existing subscription.
 *
 * Security:
 * - Layer 1 (App Check): Independently verifies `X-Firebase-AppCheck` via Admin App Check SDK.
 *   Rejects any invalid/tampered token with 401 (`INVALID_APP_CHECK_TOKEN`).
 *   Missing tokens are controlled by `ENFORCE_APP_CHECK === 'true'` so older app versions
 *   continue verifying seamlessly during phased rollout, then strict enforcement can be enabled
 *   without code changes.
 * - Layer 2 (Auth): Always requires a valid Firebase Auth ID token in `Authorization: Bearer <idToken>`.
 * - Layer 3 (Play Billing): Verifies purchaseToken directly against Google Play Developer API Subscriptions V2.
 * - Rejects token hijacking if a token is already bound to a different Firebase UID.
 * - Writes the verified entitlement document via Admin SDK (client writes are blocked in rules).
 */
exports.verifyPlaySubscription = onRequest(
  {
    region: 'us-central1',
    secrets: [playServiceAccountJson],
    timeoutSeconds: 30,
    memory: '256MiB',
  },
  async (req, res) => {
    if (req.method !== 'POST') {
      res.status(405).json({ error: 'METHOD_NOT_ALLOWED' });
      return;
    }

    let currentStep = 'request_init';
    let verifiedUid = null;
    let requestedProductId = SUBSCRIPTION_PRODUCT_ID;
    let tokenHashPrefix = null;

    try {
      // Layer 1: Independent Firebase App Check verification
      const appCheckToken = (req.get('X-Firebase-AppCheck') || '').trim();
      const enforceAppCheck = process.env.ENFORCE_APP_CHECK === 'true';
      let appCheckAppId = null;

      if (appCheckToken) {
        try {
          const appCheckClaims = await admin.appCheck().verifyToken(appCheckToken);
          appCheckAppId = appCheckClaims?.appId || null;
        } catch (appCheckErr) {
          logger.warn('Rejected invalid Firebase App Check token', {
            code: appCheckErr?.code || 'unknown',
            message: appCheckErr?.message || String(appCheckErr),
          });
          res.status(401).json({
            error: 'INVALID_APP_CHECK_TOKEN',
            message: 'Uygulama güvenlik doğrulaması (App Check) başarısız oldu. Lütfen tekrar deneyin.',
          });
          return;
        }
      } else if (enforceAppCheck) {
        logger.warn('Rejected request missing required Firebase App Check token');
        res.status(401).json({
          error: 'MISSING_APP_CHECK_TOKEN',
          message: 'Uygulama güvenlik doğrulaması eksik. Lütfen Soyken Play uygulamasını güncelleyin.',
        });
        return;
      }

      // Layer 2: Independent Firebase Auth ID token verification (always required)
      const authHeader = req.get('Authorization') || '';
      if (!authHeader.startsWith('Bearer ')) {
        res.status(401).json({ error: 'MISSING_AUTH_TOKEN' });
        return;
      }

      const idToken = authHeader.slice('Bearer '.length).trim();
      if (!idToken) {
        res.status(401).json({ error: 'INVALID_AUTH_TOKEN' });
        return;
      }

      let decodedToken;
      try {
        decodedToken = await admin.auth().verifyIdToken(idToken, true);
      } catch (authErr) {
        logger.warn('Rejected invalid Firebase Auth ID token', {
          code: authErr?.code || 'unknown',
          message: authErr?.message || String(authErr),
        });
        res.status(401).json({
          error: 'INVALID_AUTH_TOKEN',
          message: 'Oturum doğrulaması geçersiz. Lütfen Google hesabınızla yeniden giriş yapın.',
        });
        return;
      }
      const uid = decodedToken.uid;
      verifiedUid = uid;

      if (!appCheckToken) {
        logger.warn('missing_app_check_token_legacy_client', {
          uid,
          enforceAppCheck: false,
        });
      } else {
        logger.info('Verified Firebase App Check and Auth tokens', {
          uid,
          appCheckAppId,
        });
      }

      const body = req.body && typeof req.body === 'object' ? req.body : {};
      const purchaseToken =
        typeof body.purchaseToken === 'string' ? body.purchaseToken.trim() : '';
      requestedProductId =
        typeof body.productId === 'string' ? body.productId.trim() : SUBSCRIPTION_PRODUCT_ID;

      if (!purchaseToken || purchaseToken.length < 16 || purchaseToken.length > 4096) {
        res.status(400).json({ error: 'INVALID_PURCHASE_TOKEN' });
        return;
      }

      if (requestedProductId !== SUBSCRIPTION_PRODUCT_ID) {
        res.status(400).json({ error: 'UNSUPPORTED_PRODUCT_ID' });
        return;
      }

      // Prevent cross-account purchase token replay
      currentStep = 'firestore_token_map_lookup';
      const tokenHash = hashPurchaseToken(purchaseToken);
      tokenHashPrefix = tokenHash.slice(0, 12);
      const existingMapping = await db
        .collection('play_purchase_tokens')
        .doc(tokenHash)
        .get();
      if (existingMapping.exists && existingMapping.data()?.uid && existingMapping.data().uid !== uid) {
        logger.warn('Purchase token already bound to another account', {
          requestUid: uid,
          tokenHashPrefix,
        });
        res.status(409).json({
          error: 'TOKEN_OWNED_BY_ANOTHER_ACCOUNT',
          message: 'Bu abonelik başka bir Google hesabına tanımlıdır.',
        });
        return;
      }

      currentStep = 'play_client_init';
      const publisher = createAndroidPublisherClient(playServiceAccountJson.value());
      const verified = await verifyAndPersistSubscription({
        uid,
        purchaseToken,
        publisher,
        source: 'client_verify',
        onStep: (step) => {
          currentStep = step;
        },
      });

      res.status(200).json({
        active: verified.active,
        subscriptionState: verified.subscriptionState,
        productId: verified.productId,
        basePlanId: verified.basePlanId,
        expiryTimeMillis: verified.expiryTimeMillis,
        autoRenewing: verified.autoRenewing,
        orderId: verified.orderId,
        verifiedAtMillis: Date.now(),
      });
    } catch (err) {
      const upstream = extractSafeUpstreamError(err);
      const status = err?.code === 404 || err?.status === 404 ? 404 : 500;
      logger.error('verifyPlaySubscription failed', {
        status,
        step: currentStep,
        uid: verifiedUid,
        packageName: PACKAGE_NAME,
        productId: requestedProductId,
        tokenHashPrefix,
        serviceAccountEmail: extractSafeServiceAccountEmail(),
        upstreamStatus: upstream.upstreamStatus,
        upstreamErrorCode: upstream.upstreamErrorCode,
        upstreamDomain: upstream.upstreamDomain,
        upstreamReason: upstream.upstreamReason,
        errorDetail: upstream.errorDetail,
      });
      res.status(status).json({
        error: status === 404 ? 'PURCHASE_NOT_FOUND' : 'VERIFICATION_FAILED',
        message: 'Abonelik doğrulaması tamamlanamadı.',
      });
    }
  },
);

/**
 * Pub/Sub listener for Google Play Real-Time Developer Notifications (RTDN).
 * Delegated to standalone `./playRtdn` module for transactional stale-token protection,
 * legacy entitlement backward compatibility, voidedPurchaseNotification handling,
 * strict monthly/yearly basePlanId validation, idempotency, and transient-error retries.
 * Existing `verifyPlaySubscription` and all its helper functions above remain completely untouched.
 */
const { createPlayRtdnHandler } = require('./playRtdn');

const handlePlayRtdnEvent = createPlayRtdnHandler({
  db,
  createPublisher: () => createAndroidPublisherClient(playServiceAccountJson.value()),
  logger,
  fieldValue: FieldValue,
  packageName: PACKAGE_NAME,
  productId: SUBSCRIPTION_PRODUCT_ID,
  allowedBasePlans: ALLOWED_BASE_PLANS,
});

exports.playRtdnWebhook = onMessagePublished(
  {
    topic: RTDN_TOPIC_NAME,
    region: 'us-central1',
    secrets: [playServiceAccountJson],
    timeoutSeconds: 30,
    memory: '256MiB',
    retry: true,
  },
  async (event) => {
    await handlePlayRtdnEvent(event);
  },
);

// -----------------------------------------------------------------------------
// Soyken Play - Watch Party ("Birlikte Izle") Cloud Functions
// Uses the exact existing named Firestore database (`db`) and verified RTDB URL.
// Existing verifyPlaySubscription and playRtdnWebhook above are completely untouched.
// -----------------------------------------------------------------------------
const { createWatchPartyFunctions } = require('./watchParty');
const watchPartyEndpoints = createWatchPartyFunctions({ admin, db });
exports.createWatchPartyRoom = watchPartyEndpoints.createWatchPartyRoom;
exports.joinWatchPartyRoom = watchPartyEndpoints.joinWatchPartyRoom;
exports.leaveWatchPartyRoom = watchPartyEndpoints.leaveWatchPartyRoom;
exports.closeWatchPartyRoom = watchPartyEndpoints.closeWatchPartyRoom;
exports.sendPlaybackCommand = watchPartyEndpoints.sendPlaybackCommand;
exports.sendWatchPartyMessage = watchPartyEndpoints.sendWatchPartyMessage;
exports.reconcileWatchPartyCleanup = watchPartyEndpoints.reconcileWatchPartyCleanup;

