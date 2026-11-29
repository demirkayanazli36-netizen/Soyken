'use strict';

const crypto = require('node:crypto');

const PACKAGE_NAME = 'com.aistudio.soykenplay.txvqen';
const SUBSCRIPTION_PRODUCT_ID = 'soyken_premium';
const ALLOWED_BASE_PLANS = new Set(['monthly', 'yearly']);

const RTDN_COLLECTIONS = Object.freeze({
  USERS: 'users',
  ENTITLEMENTS: 'entitlements',
  PREMIUM_DOC: 'premium',
  PURCHASE_TOKENS: 'play_purchase_tokens',
  RTDN_EVENTS: 'play_rtdn_events',
});

// Maximum age of a retried Pub/Sub RTDN message before stopping retries (24 hours).
const MAX_RTDN_EVENT_AGE_MS = 24 * 60 * 60 * 1000;

// Google Play RTDN VoidedPurchaseNotification constants.
const VOIDED_PRODUCT_TYPE = Object.freeze({
  SUBSCRIPTION: 1,
  ONE_TIME: 2,
});

const VOIDED_REFUND_TYPE = Object.freeze({
  FULL_REFUND: 1,
  QUANTITY_BASED_PARTIAL_REFUND: 2,
});

// Google Play Subscriptions V2 states that keep Premium access active.
const ALWAYS_ENTITLED_STATES = new Set([
  'SUBSCRIPTION_STATE_ACTIVE',
  'SUBSCRIPTION_STATE_IN_GRACE_PERIOD',
]);

// Transient gRPC / Firestore error codes (both string and numeric forms).
const TRANSIENT_GRPC_CODES = new Set([
  1, // CANCELLED
  2, // UNKNOWN
  4, // DEADLINE_EXCEEDED
  8, // RESOURCE_EXHAUSTED
  10, // ABORTED
  13, // INTERNAL
  14, // UNAVAILABLE
  'cancelled',
  'unknown',
  'deadline-exceeded',
  'deadline_exceeded',
  'resource-exhausted',
  'resource_exhausted',
  'aborted',
  'internal',
  'unavailable',
]);

const TRANSIENT_HTTP_STATUSES = new Set([408, 429, 500, 502, 503, 504]);

const TRANSIENT_NETWORK_CODES = new Set([
  'ECONNRESET',
  'ECONNREFUSED',
  'ETIMEDOUT',
  'EAI_AGAIN',
  'ENOTFOUND',
  'EPIPE',
  'EHOSTUNREACH',
  'ENETUNREACH',
  'UND_ERR_CONNECT_TIMEOUT',
  'UND_ERR_HEADERS_TIMEOUT',
  'UND_ERR_SOCKET',
  'FETCH_ERROR',
]);

function hashPurchaseToken(purchaseToken) {
  return crypto.createHash('sha256').update(purchaseToken).digest('hex');
}

/**
 * Parses Google Play order IDs into canonical base order ID and renewal sequence.
 * Examples:
 * - "GPA.1234-5678-9012-34567"    -> { baseOrderId: "GPA.1234-5678-9012-34567", renewalSeq: 0 }
 * - "GPA.1234-5678-9012-34567..0" -> { baseOrderId: "GPA.1234-5678-9012-34567", renewalSeq: 1 }
 * - "GPA.1234-5678-9012-34567..2" -> { baseOrderId: "GPA.1234-5678-9012-34567", renewalSeq: 3 }
 */
function parseGooglePlayOrderId(orderId) {
  if (typeof orderId !== 'string') {
    return { baseOrderId: '', renewalSeq: -1 };
  }
  const trimmed = orderId.trim();
  if (!trimmed) {
    return { baseOrderId: '', renewalSeq: -1 };
  }
  const renewalMatch = /^(.+?)\.\.(\d+)$/.exec(trimmed);
  if (renewalMatch) {
    return {
      baseOrderId: renewalMatch[1],
      renewalSeq: Number(renewalMatch[2]) + 1,
    };
  }
  return { baseOrderId: trimmed, renewalSeq: 0 };
}

function extractBaseOrderId(orderId) {
  return parseGooglePlayOrderId(orderId).baseOrderId;
}

function extractOrderRenewalSeq(orderId) {
  return parseGooglePlayOrderId(orderId).renewalSeq;
}

function isSameSubscriptionFamily(orderIdA, orderIdB) {
  const baseA = extractBaseOrderId(orderIdA);
  const baseB = extractBaseOrderId(orderIdB);
  return Boolean(baseA && baseB && baseA === baseB);
}

function sanitizeSafeLogText(value, maxLength = 160) {
  if (typeof value !== 'string') return null;
  const cleaned = value
    .replace(/-----BEGIN [^-]+-----[\s\S]*?-----END [^-]+-----/gi, '[REDACTED_KEY]')
    .replace(/Bearer\s+[A-Za-z0-9\-._~+/]+=*/gi, 'Bearer [REDACTED]')
    .replace(/https?:\/\/\S+/gi, '[REDACTED_URL]')
    .replace(/\/tokens\/[^\s/?#]+/gi, '/tokens/[REDACTED]')
    .replace(/[A-Za-z0-9+/_-]{48,}/g, '[REDACTED_TOKEN]')
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!cleaned) return null;
  return cleaned.length > maxLength ? `${cleaned.slice(0, maxLength)}...` : cleaned;
}

/**
 * Classifies whether an error during RTDN processing is transient (safe to retry
 * via Pub/Sub `retry: true`) or permanent (must be logged and acknowledged to avoid
 * infinite retry storms).
 */
function isTransientRtdnError(err) {
  if (!err || typeof err !== 'object') {
    return false;
  }

  const httpStatus =
    typeof err?.response?.status === 'number'
      ? err.response.status
      : typeof err?.status === 'number'
        ? err.status
        : typeof err?.code === 'number' && err.code >= 100
          ? err.code
          : null;

  if (httpStatus !== null) {
    if (TRANSIENT_HTTP_STATUSES.has(httpStatus)) {
      return true;
    }
    if (httpStatus >= 400 && httpStatus < 500) {
      return false;
    }
  }

  const rawCode = err?.code;
  if (typeof rawCode === 'number' && TRANSIENT_GRPC_CODES.has(rawCode)) {
    return true;
  }
  if (typeof rawCode === 'string') {
    const trimmedCode = rawCode.trim();
    if (TRANSIENT_NETWORK_CODES.has(trimmedCode)) {
      return true;
    }
    if (TRANSIENT_GRPC_CODES.has(trimmedCode.toLowerCase())) {
      return true;
    }
  }

  const causeCode = err?.cause?.code;
  if (typeof causeCode === 'string' && TRANSIENT_NETWORK_CODES.has(causeCode.trim())) {
    return true;
  }

  const message = String(err?.message || '').toLowerCase();
  if (
    message.includes('timeout') ||
    message.includes('timed out') ||
    message.includes('socket hang up') ||
    message.includes('econnreset') ||
    message.includes('temporarily unavailable') ||
    message.includes('rate limit') ||
    message.includes('too many requests') ||
    message.includes('deadline exceeded') ||
    message.includes('transaction lock') ||
    message.includes('contention')
  ) {
    return true;
  }

  return false;
}

/**
 * Standalone RTDN parser for Google Play Subscriptions V2 responses.
 * Strictly validates `productId === 'soyken_premium'` AND `basePlanId` in
 * `{'monthly', 'yearly'}` before granting Premium entitlement.
 */
function parseRtdnSubscriptionV2Response(
  subscriptionV2,
  {
    productId: expectedProductId = SUBSCRIPTION_PRODUCT_ID,
    allowedBasePlans = ALLOWED_BASE_PLANS,
    nowMs = Date.now(),
  } = {},
) {
  const payload = subscriptionV2 && typeof subscriptionV2 === 'object' ? subscriptionV2 : {};
  const subscriptionState =
    typeof payload.subscriptionState === 'string' && payload.subscriptionState.trim()
      ? payload.subscriptionState.trim()
      : 'SUBSCRIPTION_STATE_UNSPECIFIED';

  const lineItems = Array.isArray(payload.lineItems) ? payload.lineItems : [];

  // Prefer line item matching both expected productId and an allowed base plan.
  const matchedItem =
    lineItems.find(
      (item) =>
        item?.productId === expectedProductId &&
        allowedBasePlans.has(String(item?.offerDetails?.basePlanId || '').trim()),
    ) ||
    lineItems.find((item) => item?.productId === expectedProductId) ||
    lineItems[0] ||
    null;

  const productId =
    typeof matchedItem?.productId === 'string' && matchedItem.productId.trim()
      ? matchedItem.productId.trim()
      : expectedProductId;
  const rawBasePlanId =
    typeof matchedItem?.offerDetails?.basePlanId === 'string'
      ? matchedItem.offerDetails.basePlanId.trim()
      : '';
  const isAllowedBasePlan = allowedBasePlans.has(rawBasePlanId);
  const basePlanId = isAllowedBasePlan ? rawBasePlanId : '';

  const expiryTimeIso = matchedItem?.expiryTime || null;
  const expiryTimeMillis = expiryTimeIso ? Date.parse(expiryTimeIso) || 0 : 0;
  const autoRenewing = Boolean(matchedItem?.autoRenewingPlan?.autoRenewEnabled);
  const acknowledgementState =
    typeof payload.acknowledgementState === 'string' && payload.acknowledgementState.trim()
      ? payload.acknowledgementState.trim()
      : 'ACKNOWLEDGEMENT_STATE_UNSPECIFIED';
  const orderId = typeof payload.latestOrderId === 'string' ? payload.latestOrderId.trim() : '';
  const obfuscatedExternalAccountId =
    typeof payload.externalAccountIdentifiers?.obfuscatedExternalAccountId === 'string'
      ? payload.externalAccountIdentifiers.obfuscatedExternalAccountId.trim()
      : '';

  const isUnexpired = expiryTimeMillis > nowMs;

  const stateEntitled =
    ALWAYS_ENTITLED_STATES.has(subscriptionState) ||
    (subscriptionState === 'SUBSCRIPTION_STATE_CANCELED' && isUnexpired);

  const isEntitled =
    productId === expectedProductId && isAllowedBasePlan && stateEntitled;

  return {
    active: isEntitled,
    subscriptionState,
    productId,
    basePlanId,
    rawBasePlanId,
    isAllowedBasePlan,
    expiryTimeMillis,
    autoRenewing,
    acknowledgementState,
    orderId,
    obfuscatedExternalAccountId,
  };
}

/**
 * Classifies an incoming decoded Google Play RTDN payload.
 */
function classifyRtdnNotification(notification) {
  if (!notification || typeof notification !== 'object') {
    return { kind: 'UNSUPPORTED', reason: 'invalid_object' };
  }

  if (notification.testNotification) {
    return {
      kind: 'TEST',
      version: notification.testNotification.version || null,
    };
  }

  const subNotification = notification.subscriptionNotification;
  if (subNotification && typeof subNotification === 'object') {
    const purchaseToken =
      typeof subNotification.purchaseToken === 'string'
        ? subNotification.purchaseToken.trim()
        : '';
    if (!purchaseToken) {
      return { kind: 'UNSUPPORTED', reason: 'missing_subscription_purchase_token' };
    }
    return {
      kind: 'SUBSCRIPTION',
      purchaseToken,
      notificationType: subNotification.notificationType ?? 'unknown',
      subscriptionId:
        typeof subNotification.subscriptionId === 'string'
          ? subNotification.subscriptionId.trim()
          : '',
    };
  }

  const voidedNotification = notification.voidedPurchaseNotification;
  if (voidedNotification && typeof voidedNotification === 'object') {
    const purchaseToken =
      typeof voidedNotification.purchaseToken === 'string'
        ? voidedNotification.purchaseToken.trim()
        : '';
    const orderId =
      typeof voidedNotification.orderId === 'string' ? voidedNotification.orderId.trim() : '';
    const productType =
      typeof voidedNotification.productType === 'number'
        ? voidedNotification.productType
        : null;
    const refundType =
      typeof voidedNotification.refundType === 'number'
        ? voidedNotification.refundType
        : null;

    if (productType === VOIDED_PRODUCT_TYPE.ONE_TIME) {
      return { kind: 'UNSUPPORTED', reason: 'voided_one_time_product' };
    }
    if (!purchaseToken) {
      return { kind: 'UNSUPPORTED', reason: 'missing_voided_purchase_token' };
    }
    return {
      kind: 'VOIDED_PURCHASE',
      purchaseToken,
      orderId,
      productType,
      refundType,
      isPartialRefund: refundType === VOIDED_REFUND_TYPE.QUANTITY_BASED_PARTIAL_REFUND,
      isFullRefund: refundType === VOIDED_REFUND_TYPE.FULL_REFUND,
    };
  }

  return { kind: 'UNSUPPORTED', reason: 'non_subscription_event' };
}

/**
 * Computes a deterministic Firestore document ID for idempotency / duplicate suppression.
 */
function buildRtdnDedupKey({
  eventId,
  packageName,
  eventTimeMillis,
  tokenHash,
  kind,
  notificationType,
  orderId,
  refundType,
}) {
  const trimmedEventId = typeof eventId === 'string' ? eventId.trim() : '';
  if (trimmedEventId && /^[A-Za-z0-9._:-]{4,128}$/.test(trimmedEventId)) {
    return `msg_${trimmedEventId}`;
  }
  const canonical = JSON.stringify({
    packageName: packageName || '',
    eventTimeMillis: String(eventTimeMillis || ''),
    tokenHash: tokenHash || '',
    kind: kind || '',
    notificationType: String(notificationType ?? ''),
    orderId: orderId || '',
    refundType: String(refundType ?? ''),
  });
  return `evt_${crypto.createHash('sha256').update(canonical).digest('hex').slice(0, 40)}`;
}

/**
 * Determines whether the existing entitlement document is currently granting valid Premium access.
 */
function isEntitlementEffectivelyActive(existing, nowMs) {
  if (!existing || existing.active !== true) {
    return false;
  }
  const expiry = Number(existing.expiryTimeMillis || 0);
  if (expiry > 0 && nowMs > expiry) {
    return false;
  }
  return true;
}

/**
 * Resolves the effective stored purchaseTokenHash on an existing entitlement document.
 *
 * CRITICAL BACKWARD-COMPATIBILITY GUARD:
 * Because `verifyPlaySubscription` writes with `{ merge: true }` and does NOT set
 * `purchaseTokenHash`, a user who previously had Token A (written by RTDN with
 * `purchaseTokenHash = hashA`, `lastRtdnOrderId = GPA.A`) and later purchases Token B
 * via `verifyPlaySubscription` (`orderId = GPA.B`) will temporarily have a STALE
 * `purchaseTokenHash = hashA` alongside `orderId = GPA.B`.
 *
 * Detecting `orderId` family divergence against `lastRtdnOrderId` invalidates the stale
 * hash so Token A can NEVER mistakenly match Token B's entitlement.
 */
function resolveEffectiveExistingTokenHash(existing) {
  if (!existing || typeof existing.purchaseTokenHash !== 'string') {
    return null;
  }
  const storedHash = existing.purchaseTokenHash.trim();
  if (!storedHash) {
    return null;
  }
  const existingOrderId = typeof existing.orderId === 'string' ? existing.orderId.trim() : '';
  const lastRtdnOrderId =
    typeof existing.lastRtdnOrderId === 'string' ? existing.lastRtdnOrderId.trim() : '';

  if (existingOrderId && lastRtdnOrderId && !isSameSubscriptionFamily(existingOrderId, lastRtdnOrderId)) {
    return null;
  }
  return storedHash;
}

/**
 * Classifies ownership relation between an existing Firestore entitlement document
 * and an incoming Google Play Subscriptions V2 verification result.
 *
 * Returns:
 * - 'SAME_SUBSCRIPTION'      : Deterministically same subscription (token hash or base orderId match)
 * - 'DIFFERENT_SUBSCRIPTION' : Deterministically different subscription
 * - 'UNCERTAIN_LEGACY'       : Legacy doc without purchaseTokenHash and without orderId linkage
 * - 'NO_EXISTING'            : No prior entitlement document exists
 */
function classifySubscriptionOwnership(existing, incoming, incomingTokenHash) {
  if (!existing || typeof existing !== 'object') {
    return 'NO_EXISTING';
  }

  const effectiveExistingHash = resolveEffectiveExistingTokenHash(existing);
  const existingOrderId = typeof existing.orderId === 'string' ? existing.orderId.trim() : '';
  const incomingOrderId = typeof incoming.orderId === 'string' ? incoming.orderId.trim() : '';

  if (effectiveExistingHash) {
    if (effectiveExistingHash === incomingTokenHash) {
      if (existingOrderId && incomingOrderId && !isSameSubscriptionFamily(existingOrderId, incomingOrderId)) {
        return 'DIFFERENT_SUBSCRIPTION';
      }
      return 'SAME_SUBSCRIPTION';
    }
    return 'DIFFERENT_SUBSCRIPTION';
  }

  // Legacy doc (written by verifyPlaySubscription without purchaseTokenHash, or stale hash invalidated above).
  if (existingOrderId && incomingOrderId) {
    return isSameSubscriptionFamily(existingOrderId, incomingOrderId)
      ? 'SAME_SUBSCRIPTION'
      : 'DIFFERENT_SUBSCRIPTION';
  }

  return 'UNCERTAIN_LEGACY';
}

/**
 * Pure, deterministic transaction transition evaluator.
 * Protects active Premium entitlements against:
 * - Old subscription token expiry / cancellation / revocation / voided purchase overwriting new Premium
 * - Legacy entitlement docs without purchaseTokenHash being wrongly revoked when ownership is uncertain
 * - Concurrent / out-of-order RTDN responses regressing a newer renewal or fresher API snapshot
 * - Partial refunds (`refundType === 2`) or old-cycle order refunds revoking an active subscription
 * - Invalid/unknown basePlanId overwriting a valid monthly/yearly Premium entitlement
 */
function evaluateEntitlementTransition({
  existing,
  incoming,
  incomingTokenHash,
  kind,
  voidedContext = null,
  nowMs = Date.now(),
  fetchedAtMillis = nowMs,
}) {
  const ownership = classifySubscriptionOwnership(existing, incoming, incomingTokenHash);
  const existingActive = isEntitlementEffectivelyActive(existing, nowMs);
  const existingExpiry = Number(existing?.expiryTimeMillis || 0);
  const incomingExpiry = Number(incoming?.expiryTimeMillis || 0);
  const existingOrderSeq = extractOrderRenewalSeq(existing?.orderId);
  const incomingOrderSeq = extractOrderRenewalSeq(incoming?.orderId);
  const existingLastFetchedAt = Number(existing?.lastRtdnFetchedAtMillis || 0);

  // 1) Strict monthly/yearly basePlanId validation:
  //    - Any non-empty basePlanId outside {monthly, yearly} is strictly rejected and never writes entitlement.
  //    - Missing basePlanId cannot grant active entitlement or overwrite an existing active entitlement
  //      unless Google Play explicitly reports a non-entitled state (e.g. EXPIRED/ON_HOLD) for the exact same subscription.
  const hasUnsupportedNonEmptyPlan = Boolean(incoming.rawBasePlanId) && !incoming.isAllowedBasePlan;
  if (hasUnsupportedNonEmptyPlan) {
    return {
      shouldWriteEntitlement: false,
      outcome: 'IGNORED_UNSUPPORTED_BASE_PLAN',
      reason: `Unsupported basePlanId "${incoming.rawBasePlanId}" rejected in RTDN`,
      ownership,
    };
  }
  if (!incoming.isAllowedBasePlan && existingActive && ownership !== 'SAME_SUBSCRIPTION') {
    return {
      shouldWriteEntitlement: false,
      outcome: 'IGNORED_UNSUPPORTED_BASE_PLAN',
      reason: 'Missing basePlanId cannot overwrite active entitlement without exact subscription match',
      ownership,
    };
  }

  // 2) Voided purchase special diagnostics (partial refund or old-cycle order refund while still active).
  if (kind === 'VOIDED_PURCHASE' && voidedContext) {
    const voidedOrderId = voidedContext.orderId || '';
    const voidedSeq = extractOrderRenewalSeq(voidedOrderId);
    const sameFamilyAsIncoming =
      voidedOrderId && incoming.orderId && isSameSubscriptionFamily(voidedOrderId, incoming.orderId);

    // If Play API confirms the subscription is STILL active (e.g., partial refund or old-cycle refund),
    // never revoke access; preserve/update authoritative active state cleanly.
    if (incoming.active) {
      if (voidedContext.isPartialRefund) {
        if (ownership === 'DIFFERENT_SUBSCRIPTION' && existingActive && existingExpiry > incomingExpiry) {
          return {
            shouldWriteEntitlement: false,
            outcome: 'IGNORED_OLDER_SUBSCRIPTION_PARTIAL_REFUND',
            reason: 'Partial refund on older subscription does not downgrade newer active entitlement',
            ownership,
          };
        }
        return {
          shouldWriteEntitlement: true,
          outcome: 'UPDATED_PARTIAL_REFUND_STILL_ACTIVE',
          reason: 'Partial refund verified via Play API; subscription remains active',
          ownership,
        };
      }
      if (sameFamilyAsIncoming && voidedSeq >= 0 && incomingOrderSeq > voidedSeq) {
        return {
          shouldWriteEntitlement: true,
          outcome: 'UPDATED_OLD_ORDER_REFUND_STILL_ACTIVE',
          reason: 'Refund was for an older renewal order while current cycle remains active',
          ownership,
        };
      }
      // Refund without revoke (Play API still returns ACTIVE/CANCELED-unexpired).
      if (ownership === 'DIFFERENT_SUBSCRIPTION' && existingActive && existingExpiry > incomingExpiry) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_OLDER_ACTIVE_SUBSCRIPTION',
          reason: 'Older subscription remains shorter than current active entitlement',
          ownership,
        };
      }
      return {
        shouldWriteEntitlement: true,
        outcome: 'UPDATED_VOIDED_STILL_ACTIVE',
        reason: 'Voided purchase verified via Play API; subscription remains entitled',
        ownership,
      };
    }

    // Play API confirms subscription is NO LONGER active.
    // Still verify we are not revoking a different or uncertain legacy active subscription.
    if (existingActive) {
      if (ownership === 'DIFFERENT_SUBSCRIPTION') {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_OLD_SUBSCRIPTION_VOID',
          reason: 'Voided purchase belongs to a different/older subscription; active Premium preserved',
          ownership,
        };
      }
      if (ownership === 'UNCERTAIN_LEGACY') {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_UNCERTAIN_LEGACY_OWNERSHIP',
          reason: 'Cannot deterministically match voided token to legacy active entitlement; preserving Premium',
          ownership,
        };
      }
      // Same subscription: verify the voided order is not from an older renewal cycle than existing.
      if (
        voidedOrderId &&
        existing?.orderId &&
        isSameSubscriptionFamily(voidedOrderId, existing.orderId) &&
        voidedSeq >= 0 &&
        existingOrderSeq > voidedSeq
      ) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_VOIDED_ORDER',
          reason: 'Voided order belongs to an older renewal cycle than current active entitlement',
          ownership,
        };
      }
    }
  }

  // 3) Inactive incoming state (EXPIRED / REVOKED / ON_HOLD / PAUSED / CANCELED-expired).
  if (!incoming.active) {
    if (existingActive) {
      if (ownership === 'DIFFERENT_SUBSCRIPTION') {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_OLD_TOKEN_INACTIVE',
          reason: 'Inactive RTDN for an older/different subscription cannot overwrite active Premium',
          ownership,
        };
      }
      if (ownership === 'UNCERTAIN_LEGACY') {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_UNCERTAIN_LEGACY_OWNERSHIP',
          reason: 'Existing legacy Premium doc lacks deterministic token/orderId match; preserving Premium',
          ownership,
        };
      }
      // Same subscription: protect against out-of-order / concurrent stale API snapshots.
      if (existingOrderSeq >= 0 && incomingOrderSeq >= 0 && existingOrderSeq > incomingOrderSeq) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_RENEWAL_SEQUENCE',
          reason: 'Incoming inactive state is from an older renewal sequence than committed entitlement',
          ownership,
        };
      }
      if (existingLastFetchedAt > 0 && fetchedAtMillis < existingLastFetchedAt) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_CONCURRENT_SNAPSHOT',
          reason: 'Incoming inactive API snapshot is older than already-committed RTDN snapshot',
          ownership,
        };
      }
    }

    return {
      shouldWriteEntitlement: true,
      outcome: kind === 'VOIDED_PURCHASE' ? 'REVOKED_VOIDED_PURCHASE' : 'UPDATED_INACTIVE',
      reason: 'Authoritative inactive subscription state persisted',
      ownership,
    };
  }

  // 4) Active incoming state (ACTIVE / IN_GRACE_PERIOD / CANCELED-unexpired).
  if (existingActive) {
    if (ownership === 'DIFFERENT_SUBSCRIPTION') {
      // If user already has a newer active subscription with a strictly longer expiry,
      // do not let a delayed RTDN for an older shorter-lived subscription downgrade it.
      if (existingExpiry > 0 && incomingExpiry > 0 && existingExpiry > incomingExpiry) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_SHORTER_OLD_ACTIVE_SUBSCRIPTION',
          reason: 'Older active subscription expires sooner than current active entitlement',
          ownership,
        };
      }
      return {
        shouldWriteEntitlement: true,
        outcome: 'PROMOTED_NEW_ACTIVE_SUBSCRIPTION',
        reason: 'Promoted newer/longer active subscription',
        ownership,
      };
    }

    if (ownership === 'SAME_SUBSCRIPTION') {
      if (existingOrderSeq >= 0 && incomingOrderSeq >= 0 && existingOrderSeq > incomingOrderSeq) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_RENEWAL_SEQUENCE',
          reason: 'Incoming renewal sequence is older than committed entitlement',
          ownership,
        };
      }
      if (existingLastFetchedAt > 0 && fetchedAtMillis < existingLastFetchedAt) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_CONCURRENT_SNAPSHOT',
          reason: 'Incoming active API snapshot is older than already-committed RTDN snapshot',
          ownership,
        };
      }
      // Prevent delayed active snapshot from shrinking expiryTimeMillis unless state transitioned to CANCELED/GRACE.
      if (
        existingExpiry > 0 &&
        incomingExpiry > 0 &&
        existingExpiry > incomingExpiry &&
        existing?.subscriptionState === incoming.subscriptionState
      ) {
        return {
          shouldWriteEntitlement: false,
          outcome: 'IGNORED_STALE_EXPIRY_REGRESSION',
          reason: 'Incoming active expiry is earlier than already-committed expiry',
          ownership,
        };
      }
    }
  }

  return {
    shouldWriteEntitlement: true,
    outcome: ownership === 'UNCERTAIN_LEGACY' ? 'UPDATED_ACTIVE_LEGACY_BACKFILLED' : 'UPDATED_ACTIVE',
    reason: 'Authoritative active subscription state persisted',
    ownership,
  };
}

/**
 * Factory for the hardened standalone `playRtdnWebhook` Cloud Function handler.
 * Accepts dependencies for clean dependency injection in unit tests while remaining
 * completely decoupled from `verifyPlaySubscription` and its helpers.
 */
function createPlayRtdnHandler({
  db,
  createPublisher,
  logger,
  fieldValue,
  packageName = PACKAGE_NAME,
  productId = SUBSCRIPTION_PRODUCT_ID,
  allowedBasePlans = ALLOWED_BASE_PLANS,
  maxEventAgeMs = MAX_RTDN_EVENT_AGE_MS,
  nowFn = () => Date.now(),
}) {
  return async function handlePlayRtdnEvent(event) {
    const eventId = typeof event?.id === 'string' ? event.id.trim() : '';

    // Stop retrying ancient messages if an outage lasted longer than maxEventAgeMs.
    if (event?.time) {
      const eventPublishedMs = Date.parse(event.time);
      if (Number.isFinite(eventPublishedMs) && nowFn() - eventPublishedMs > maxEventAgeMs) {
        logger.error('Dropping expired RTDN event exceeding max retry age', {
          eventId,
          eventTime: event.time,
        });
        return { status: 'DROPPED_EXPIRED_EVENT' };
      }
    }

    const rawData = event?.data?.message?.data;
    if (!rawData || typeof rawData !== 'string') {
      logger.warn('Received empty RTDN Pub/Sub payload', { eventId });
      return { status: 'IGNORED_EMPTY' };
    }

    let notification;
    try {
      const jsonStr = Buffer.from(rawData, 'base64').toString('utf8');
      notification = JSON.parse(jsonStr);
    } catch (parseErr) {
      logger.error('Failed to decode RTDN Pub/Sub JSON', {
        eventId,
        message: sanitizeSafeLogText(parseErr?.message || String(parseErr)),
      });
      return { status: 'IGNORED_INVALID_JSON' };
    }

    if (notification?.packageName !== packageName) {
      logger.warn('Ignoring RTDN for unrelated package', {
        eventId,
        packageName: sanitizeSafeLogText(String(notification?.packageName || ''), 64),
      });
      return { status: 'IGNORED_UNRELATED_PACKAGE' };
    }

    const classified = classifyRtdnNotification(notification);

    if (classified.kind === 'TEST') {
      logger.info('Received Google Play RTDN test notification', {
        eventId,
        version: classified.version,
      });
      return { status: 'TEST_NOTIFICATION_ACK', version: classified.version };
    }

    if (classified.kind === 'UNSUPPORTED') {
      logger.info('Ignoring non-subscription RTDN event', {
        eventId,
        reason: classified.reason,
      });
      return { status: 'IGNORED_UNSUPPORTED', reason: classified.reason };
    }

    const purchaseToken = classified.purchaseToken;
    const tokenHash = hashPurchaseToken(purchaseToken);
    const tokenHashPrefix = tokenHash.slice(0, 12);
    const dedupKey = buildRtdnDedupKey({
      eventId,
      packageName: notification.packageName,
      eventTimeMillis: notification.eventTimeMillis,
      tokenHash,
      kind: classified.kind,
      notificationType: classified.notificationType,
      orderId: classified.orderId,
      refundType: classified.refundType,
    });

    const dedupRef = db.collection(RTDN_COLLECTIONS.RTDN_EVENTS).doc(dedupKey);
    const tokenMapRef = db.collection(RTDN_COLLECTIONS.PURCHASE_TOKENS).doc(tokenHash);

    try {
      // Fast-path idempotency check before calling Google Play Developer API.
      const existingEventSnap = await dedupRef.get();
      if (existingEventSnap.exists && existingEventSnap.data()?.status === 'PROCESSED') {
        logger.info('Skipping duplicate RTDN event', {
          eventId,
          dedupKey,
          kind: classified.kind,
          tokenHashPrefix,
        });
        return { status: 'DUPLICATE_SKIPPED', dedupKey };
      }

      const publisher = createPublisher();

      // Always verify authoritative current subscription state via Google Play Subscriptions V2 API.
      const fetchedAtMillis = nowFn();
      const subResp = await publisher.purchases.subscriptionsv2.get({
        packageName,
        token: purchaseToken,
      });
      const parsed = parseRtdnSubscriptionV2Response(subResp?.data || {}, {
        productId,
        allowedBasePlans,
        nowMs: nowFn(),
      });

      if (!parsed.isAllowedBasePlan && parsed.rawBasePlanId) {
        logger.warn('RTDN received unsupported basePlanId from Google Play', {
          eventId,
          tokenHashPrefix,
          rawBasePlanId: sanitizeSafeLogText(parsed.rawBasePlanId, 64),
          subscriptionState: parsed.subscriptionState,
        });
      }

      // Resolve Firebase UID from token mapping first, falling back to obfuscatedExternalAccountId.
      let uid = null;
      const mappingSnap = await tokenMapRef.get();
      if (mappingSnap.exists && typeof mappingSnap.data()?.uid === 'string' && mappingSnap.data().uid.trim()) {
        uid = mappingSnap.data().uid.trim();
      } else if (parsed.obfuscatedExternalAccountId) {
        uid = parsed.obfuscatedExternalAccountId;
      }

      if (!uid) {
        logger.warn('Could not resolve Firebase UID for RTDN event', {
          eventId,
          kind: classified.kind,
          notificationType: classified.notificationType ?? null,
          tokenHashPrefix,
        });
        return { status: 'IGNORED_UNRESOLVED_UID', tokenHashPrefix };
      }

      // Server-side acknowledge if active & allowed plan & not yet acknowledged.
      if (
        parsed.active &&
        parsed.acknowledgementState !== 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED'
      ) {
        try {
          await publisher.purchases.subscriptions.acknowledge({
            packageName,
            subscriptionId: parsed.productId,
            token: purchaseToken,
            requestBody: {
              developerPayload: `soyken_play:${uid}:rtdn_${classified.kind.toLowerCase()}`,
            },
          });
          logger.info('Acknowledged subscription via RTDN', {
            eventId,
            uid,
            basePlanId: parsed.basePlanId,
            tokenHashPrefix,
          });
        } catch (ackErr) {
          if (isTransientRtdnError(ackErr)) {
            throw ackErr;
          }
          // Non-transient acknowledge errors (e.g. already acknowledged) should not block state sync.
          logger.warn('Non-transient RTDN acknowledge warning', {
            eventId,
            uid,
            tokenHashPrefix,
            message: sanitizeSafeLogText(ackErr?.message || String(ackErr)),
          });
        }
      }

      const entitlementRef = db
        .collection(RTDN_COLLECTIONS.USERS)
        .doc(uid)
        .collection(RTDN_COLLECTIONS.ENTITLEMENTS)
        .doc(RTDN_COLLECTIONS.PREMIUM_DOC);

      const serverTs = fieldValue.serverTimestamp();

      // Atomic Firestore transaction: enforces idempotency + protects active Premium against
      // old tokens, concurrent races, uncertain legacy docs, and partial/old-order refunds.
      const txResult = await db.runTransaction(async (tx) => {
        const txDedupSnap = await tx.get(dedupRef);
        if (txDedupSnap.exists && txDedupSnap.data()?.status === 'PROCESSED') {
          return {
            status: 'DUPLICATE_SKIPPED',
            shouldWriteEntitlement: false,
            outcome: 'DUPLICATE_SKIPPED',
            reason: 'Processed concurrently by another invocation',
          };
        }

        const existingSnap = await tx.get(entitlementRef);
        const existingData = existingSnap.exists ? existingSnap.data() : null;

        const decision = evaluateEntitlementTransition({
          existing: existingData,
          incoming: parsed,
          incomingTokenHash: tokenHash,
          kind: classified.kind,
          voidedContext:
            classified.kind === 'VOIDED_PURCHASE'
              ? {
                  orderId: classified.orderId,
                  refundType: classified.refundType,
                  isPartialRefund: classified.isPartialRefund,
                  isFullRefund: classified.isFullRefund,
                }
              : null,
          nowMs: nowFn(),
          fetchedAtMillis,
        });

        if (decision.shouldWriteEntitlement) {
          const existingBasePlan =
            typeof existingData?.basePlanId === 'string' &&
            allowedBasePlans.has(existingData.basePlanId.trim())
              ? existingData.basePlanId.trim()
              : '';
          const effectiveBasePlanId = parsed.basePlanId || (!parsed.active ? existingBasePlan : '');

          const entitlementPayload = {
            active: parsed.active,
            subscriptionState: parsed.subscriptionState,
            productId: parsed.productId,
            basePlanId: effectiveBasePlanId,
            expiryTimeMillis: parsed.expiryTimeMillis,
            autoRenewing: parsed.autoRenewing,
            orderId: parsed.orderId || existingData?.orderId || '',
            purchaseTokenHash: tokenHash,
            lastRtdnOrderId: parsed.orderId || existingData?.orderId || '',
            lastRtdnFetchedAtMillis: fetchedAtMillis,
            lastRtdnOutcome: decision.outcome,
            verifiedAt: serverTs,
            updatedAt: serverTs,
          };
          tx.set(entitlementRef, entitlementPayload, { merge: true });
        }

        // Always keep token -> uid mapping updated for future lookups.
        tx.set(
          tokenMapRef,
          {
            uid,
            productId: parsed.productId,
            basePlanId: parsed.basePlanId,
            latestOrderId: parsed.orderId,
            lastSubscriptionState: parsed.subscriptionState,
            updatedAt: serverTs,
          },
          { merge: true },
        );

        // Record processed event inside the same atomic transaction.
        tx.set(dedupRef, {
          status: 'PROCESSED',
          eventId: eventId || null,
          kind: classified.kind,
          notificationType: classified.notificationType ?? null,
          refundType: classified.refundType ?? null,
          uid,
          tokenHashPrefix,
          outcome: decision.outcome,
          wroteEntitlement: decision.shouldWriteEntitlement,
          processedAt: serverTs,
        });

        return {
          status: decision.shouldWriteEntitlement ? 'SYNCHRONIZED' : 'IGNORED_PROTECTED',
          ...decision,
        };
      });

      logger.info('Completed RTDN webhook processing', {
        eventId,
        uid,
        kind: classified.kind,
        notificationType: classified.notificationType ?? null,
        refundType: classified.refundType ?? null,
        tokenHashPrefix,
        status: txResult.status,
        outcome: txResult.outcome,
        active: parsed.active,
        subscriptionState: parsed.subscriptionState,
        basePlanId: parsed.basePlanId,
      });

      return {
        ...txResult,
        uid,
        active: parsed.active,
        subscriptionState: parsed.subscriptionState,
        basePlanId: parsed.basePlanId,
      };
    } catch (err) {
      const transient = isTransientRtdnError(err);
      const logPayload = {
        eventId,
        kind: classified.kind,
        tokenHashPrefix,
        transient,
        code: err?.code ?? err?.status ?? err?.response?.status ?? null,
        message: sanitizeSafeLogText(err?.message || String(err)),
      };

      if (transient) {
        logger.error('Transient RTDN error — rethrowing for Pub/Sub retry', logPayload);
        throw err;
      }

      logger.error('Permanent RTDN error — acknowledging without retry', logPayload);
      return {
        status: 'PERMANENT_ERROR_ACKED',
        transient: false,
        code: logPayload.code,
      };
    }
  };
}

module.exports = {
  PACKAGE_NAME,
  SUBSCRIPTION_PRODUCT_ID,
  ALLOWED_BASE_PLANS,
  RTDN_COLLECTIONS,
  MAX_RTDN_EVENT_AGE_MS,
  VOIDED_PRODUCT_TYPE,
  VOIDED_REFUND_TYPE,
  hashPurchaseToken,
  parseGooglePlayOrderId,
  extractBaseOrderId,
  extractOrderRenewalSeq,
  isSameSubscriptionFamily,
  isTransientRtdnError,
  parseRtdnSubscriptionV2Response,
  classifyRtdnNotification,
  buildRtdnDedupKey,
  isEntitlementEffectivelyActive,
  resolveEffectiveExistingTokenHash,
  classifySubscriptionOwnership,
  evaluateEntitlementTransition,
  createPlayRtdnHandler,
};
