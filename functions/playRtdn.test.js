'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const {
  PACKAGE_NAME,
  SUBSCRIPTION_PRODUCT_ID,
  VOIDED_PRODUCT_TYPE,
  VOIDED_REFUND_TYPE,
  hashPurchaseToken,
  extractBaseOrderId,
  extractOrderRenewalSeq,
  isTransientRtdnError,
  parseRtdnSubscriptionV2Response,
  createPlayRtdnHandler,
} = require('./playRtdn');

// ---------------------------------------------------------------------------
// Transactional in-memory Firestore + Google Play Subscriptions V2 mocks
// ---------------------------------------------------------------------------

function createMockFirestore() {
  const docs = new Map();
  let entitlementWriteCount = 0;
  let failNextTxError = null;
  let txChain = Promise.resolve();

  function makeSnap(docPath) {
    const exists = docs.has(docPath);
    const data = exists ? structuredClone(docs.get(docPath)) : undefined;
    return {
      exists,
      id: docPath.split('/').pop(),
      data: () => (exists ? structuredClone(data) : undefined),
    };
  }

  function applySet(docPath, value, options) {
    const resolved = structuredClone(value);
    if (options && options.merge && docs.has(docPath)) {
      docs.set(docPath, { ...docs.get(docPath), ...resolved });
    } else {
      docs.set(docPath, resolved);
    }
    if (docPath.endsWith('/entitlements/premium')) {
      entitlementWriteCount += 1;
    }
  }

  function makeDocRef(docPath) {
    return {
      path: docPath,
      id: docPath.split('/').pop(),
      collection(subName) {
        return makeCollectionRef(`${docPath}/${subName}`);
      },
      async get() {
        return makeSnap(docPath);
      },
      async set(value, options) {
        applySet(docPath, value, options);
      },
    };
  }

  function makeCollectionRef(colPath) {
    return {
      path: colPath,
      doc(docId) {
        return makeDocRef(`${colPath}/${docId}`);
      },
    };
  }

  return {
    docs,
    get entitlementWriteCount() {
      return entitlementWriteCount;
    },
    seed(docPath, value) {
      docs.set(docPath, structuredClone(value));
    },
    read(docPath) {
      return docs.has(docPath) ? structuredClone(docs.get(docPath)) : null;
    },
    failNextTransactionWith(err) {
      failNextTxError = err;
    },
    collection(colName) {
      return makeCollectionRef(colName);
    },
    async runTransaction(fn) {
      // Serialize concurrent transactions just like Firestore pessimistic/optimistic commit ordering.
      const exec = txChain.then(async () => {
        if (failNextTxError) {
          const err = failNextTxError;
          failNextTxError = null;
          throw err;
        }
        const pendingWrites = [];
        const tx = {
          async get(ref) {
            return makeSnap(ref.path);
          },
          set(ref, value, options) {
            pendingWrites.push({ path: ref.path, value, options });
          },
        };
        const result = await fn(tx);
        for (const write of pendingWrites) {
          applySet(write.path, write.value, write.options);
        }
        return result;
      });
      txChain = exec.catch(() => {});
      return exec;
    },
  };
}

function createSilentLogger() {
  const entries = [];
  return {
    entries,
    info(msg, meta) {
      entries.push({ level: 'info', msg, meta });
    },
    warn(msg, meta) {
      entries.push({ level: 'warn', msg, meta });
    },
    error(msg, meta) {
      entries.push({ level: 'error', msg, meta });
    },
  };
}

function encodeRtdnEvent(payload, { id = 'msg-default-0001', time = null } = {}) {
  const data = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64');
  return {
    id,
    ...(time ? { time } : {}),
    data: { message: { data } },
  };
}

function makeSubV2Response({
  subscriptionState = 'SUBSCRIPTION_STATE_ACTIVE',
  productId = SUBSCRIPTION_PRODUCT_ID,
  basePlanId = 'monthly',
  expiryTimeMs,
  autoRenewEnabled = true,
  acknowledgementState = 'ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED',
  latestOrderId = 'GPA.1000-2000-3000-40000',
  obfuscatedExternalAccountId = 'uid_user_1',
}) {
  return {
    data: {
      subscriptionState,
      acknowledgementState,
      latestOrderId,
      externalAccountIdentifiers: obfuscatedExternalAccountId
        ? { obfuscatedExternalAccountId }
        : {},
      lineItems: [
        {
          productId,
          expiryTime: expiryTimeMs ? new Date(expiryTimeMs).toISOString() : undefined,
          offerDetails: basePlanId !== undefined ? { basePlanId } : undefined,
          autoRenewingPlan: { autoRenewEnabled },
        },
      ],
    },
  };
}

function createHarness({ nowStart = 1_750_000_000_000, playHandler, ackHandler } = {}) {
  const db = createMockFirestore();
  const logger = createSilentLogger();
  let nowMs = nowStart;
  let playGetCalls = 0;
  let playAckCalls = 0;

  const publisher = {
    purchases: {
      subscriptionsv2: {
        async get(params) {
          playGetCalls += 1;
          return playHandler(params, playGetCalls);
        },
      },
      subscriptions: {
        async acknowledge(params) {
          playAckCalls += 1;
          if (ackHandler) {
            return ackHandler(params, playAckCalls);
          }
          return { data: {} };
        },
      },
    },
  };

  const handler = createPlayRtdnHandler({
    db,
    createPublisher: () => publisher,
    logger,
    fieldValue: {
      serverTimestamp: () => ({ _serverTimestamp: nowMs }),
    },
    nowFn: () => nowMs,
  });

  return {
    db,
    logger,
    handler,
    get playGetCalls() {
      return playGetCalls;
    },
    get playAckCalls() {
      return playAckCalls;
    },
    setNow(val) {
      nowMs = val;
    },
    advanceNow(delta) {
      nowMs += delta;
    },
  };
}

// ---------------------------------------------------------------------------
// 1. Yeni abonelik (SUBSCRIPTION_PURCHASED + server-side acknowledge)
// ---------------------------------------------------------------------------

test('1. Yeni abonelik: SUBSCRIPTION_PURCHASED doğrulanır, acknowledge edilir ve Firestore yazılır', async () => {
  const now = 1_750_000_000_000;
  const expiry = now + 30 * 86_400_000;
  const token = 'token_new_purchase_001';

  const h = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
        basePlanId: 'monthly',
        expiryTimeMs: expiry,
        acknowledgementState: 'ACKNOWLEDGEMENT_STATE_PENDING',
        latestOrderId: 'GPA.1111-1111-1111-11111',
        obfuscatedExternalAccountId: 'uid_new_1',
      }),
  });

  const result = await h.handler(
    encodeRtdnEvent(
      {
        version: '1.0',
        packageName: PACKAGE_NAME,
        eventTimeMillis: String(now),
        subscriptionNotification: {
          version: '1.0',
          notificationType: 4, // SUBSCRIPTION_PURCHASED
          purchaseToken: token,
          subscriptionId: SUBSCRIPTION_PRODUCT_ID,
        },
      },
      { id: 'msg-purchase-1' },
    ),
  );

  assert.equal(result.status, 'SYNCHRONIZED');
  assert.equal(result.active, true);
  assert.equal(h.playAckCalls, 1);

  const ent = h.db.read('users/uid_new_1/entitlements/premium');
  assert.equal(ent.active, true);
  assert.equal(ent.basePlanId, 'monthly');
  assert.equal(ent.orderId, 'GPA.1111-1111-1111-11111');
  assert.equal(ent.purchaseTokenHash, hashPurchaseToken(token));
  assert.equal(ent.expiryTimeMillis, expiry);
});

// ---------------------------------------------------------------------------
// 2. Aylık ve yıllık abonelik yenileme + basePlanId doğrulaması
// ---------------------------------------------------------------------------

test('2. Aylık ve yıllık abonelik yenileme: monthly/yearly güncellenir, geçersiz basePlanId reddedilir', async () => {
  const now = 1_750_000_000_000;
  const monthlyExpiry = now + 30 * 86_400_000;
  const yearlyExpiry = now + 365 * 86_400_000;
  const tokenMonthly = 'token_monthly_renew';
  const tokenYearly = 'token_yearly_renew';
  const tokenInvalid = 'token_invalid_plan';

  const responses = {
    [tokenMonthly]: makeSubV2Response({
      basePlanId: 'monthly',
      expiryTimeMs: monthlyExpiry,
      latestOrderId: 'GPA.2222-0000-0000-00001..0',
      obfuscatedExternalAccountId: 'uid_m',
    }),
    [tokenYearly]: makeSubV2Response({
      basePlanId: 'yearly',
      expiryTimeMs: yearlyExpiry,
      latestOrderId: 'GPA.3333-0000-0000-00001..0',
      obfuscatedExternalAccountId: 'uid_y',
    }),
    [tokenInvalid]: makeSubV2Response({
      basePlanId: 'weekly_unauthorized',
      expiryTimeMs: yearlyExpiry,
      latestOrderId: 'GPA.4444-0000-0000-00001',
      obfuscatedExternalAccountId: 'uid_y',
    }),
  };

  const h = createHarness({
    nowStart: now,
    playHandler: async ({ token }) => responses[token],
  });

  // Monthly renewal
  const rMonthly = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        eventTimeMillis: String(now),
        subscriptionNotification: { notificationType: 2, purchaseToken: tokenMonthly },
      },
      { id: 'msg-renew-m' },
    ),
  );
  assert.equal(rMonthly.status, 'SYNCHRONIZED');
  assert.equal(h.db.read('users/uid_m/entitlements/premium').basePlanId, 'monthly');
  assert.equal(h.db.read('users/uid_m/entitlements/premium').active, true);

  // Yearly renewal
  const rYearly = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        eventTimeMillis: String(now),
        subscriptionNotification: { notificationType: 2, purchaseToken: tokenYearly },
      },
      { id: 'msg-renew-y' },
    ),
  );
  assert.equal(rYearly.status, 'SYNCHRONIZED');
  assert.equal(h.db.read('users/uid_y/entitlements/premium').basePlanId, 'yearly');
  assert.equal(h.db.read('users/uid_y/entitlements/premium').active, true);

  // Invalid basePlanId must NOT grant Premium or overwrite active yearly entitlement
  const parsedInvalid = parseRtdnSubscriptionV2Response(responses[tokenInvalid].data, { nowMs: now });
  assert.equal(parsedInvalid.isAllowedBasePlan, false);
  assert.equal(parsedInvalid.basePlanId, '');
  assert.equal(parsedInvalid.active, false);

  const rInvalid = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        eventTimeMillis: String(now + 1000),
        subscriptionNotification: { notificationType: 4, purchaseToken: tokenInvalid },
      },
      { id: 'msg-invalid-plan' },
    ),
  );
  assert.equal(rInvalid.status, 'IGNORED_PROTECTED');
  assert.equal(rInvalid.outcome, 'IGNORED_UNSUPPORTED_BASE_PLAN');
  assert.equal(h.db.read('users/uid_y/entitlements/premium').active, true);
  assert.equal(h.db.read('users/uid_y/entitlements/premium').basePlanId, 'yearly');
});

// ---------------------------------------------------------------------------
// 3, 4, 5, 6. İptal, Süre Dolumu, Ödeme Ek Süresi, Askıya Alınma
// ---------------------------------------------------------------------------

test('3-6. İptal (dönem sonuna kadar aktif), Ek Süre (aktif), Askıya Alınma (pasif), Süre Dolumu (pasif)', async () => {
  const now = 1_750_000_000_000;
  const futureExpiry = now + 10 * 86_400_000;
  const pastExpiry = now - 60_000;
  const token = 'token_lifecycle_001';
  const orderId = 'GPA.5555-1111-2222-33333';

  let currentPlayResponse = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'monthly',
    expiryTimeMs: futureExpiry,
    latestOrderId: orderId,
    obfuscatedExternalAccountId: 'uid_life',
  });

  const h = createHarness({
    nowStart: now,
    playHandler: async () => currentPlayResponse,
  });

  // Initial active
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 4, purchaseToken: token },
      },
      { id: 'msg-life-1' },
    ),
  );
  assert.equal(h.db.read('users/uid_life/entitlements/premium').active, true);

  // 3. Canceled (autoRenewEnabled: false, expiry still in future -> remains active)
  h.advanceNow(1000);
  currentPlayResponse = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_CANCELED',
    basePlanId: 'monthly',
    expiryTimeMs: futureExpiry,
    autoRenewEnabled: false,
    latestOrderId: orderId,
    obfuscatedExternalAccountId: 'uid_life',
  });
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 3, purchaseToken: token },
      },
      { id: 'msg-life-cancel' },
    ),
  );
  let ent = h.db.read('users/uid_life/entitlements/premium');
  assert.equal(ent.active, true);
  assert.equal(ent.autoRenewing, false);
  assert.equal(ent.subscriptionState, 'SUBSCRIPTION_STATE_CANCELED');

  // 5. Grace Period -> remains active
  h.advanceNow(1000);
  currentPlayResponse = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD',
    basePlanId: 'monthly',
    expiryTimeMs: futureExpiry,
    autoRenewEnabled: true,
    latestOrderId: orderId,
    obfuscatedExternalAccountId: 'uid_life',
  });
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 6, purchaseToken: token },
      },
      { id: 'msg-life-grace' },
    ),
  );
  ent = h.db.read('users/uid_life/entitlements/premium');
  assert.equal(ent.active, true);
  assert.equal(ent.subscriptionState, 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD');

  // 6. On Hold -> immediately deactivated
  h.advanceNow(1000);
  currentPlayResponse = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_ON_HOLD',
    basePlanId: 'monthly',
    expiryTimeMs: futureExpiry,
    autoRenewEnabled: true,
    latestOrderId: orderId,
    obfuscatedExternalAccountId: 'uid_life',
  });
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 5, purchaseToken: token },
      },
      { id: 'msg-life-hold' },
    ),
  );
  ent = h.db.read('users/uid_life/entitlements/premium');
  assert.equal(ent.active, false);
  assert.equal(ent.subscriptionState, 'SUBSCRIPTION_STATE_ON_HOLD');

  // 4. Expired -> inactive
  h.advanceNow(1000);
  currentPlayResponse = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
    basePlanId: 'monthly',
    expiryTimeMs: pastExpiry,
    autoRenewEnabled: false,
    latestOrderId: orderId,
    obfuscatedExternalAccountId: 'uid_life',
  });
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: token },
      },
      { id: 'msg-life-expired' },
    ),
  );
  ent = h.db.read('users/uid_life/entitlements/premium');
  assert.equal(ent.active, false);
  assert.equal(ent.subscriptionState, 'SUBSCRIPTION_STATE_EXPIRED');
});

// ---------------------------------------------------------------------------
// 7. Geri ödeme, ters ibraz, kısmi iade ve eski sipariş iadesi (voidedPurchaseNotification)
// ---------------------------------------------------------------------------

test('7. Geri ödeme ve ters ibraz: tam iade/ters ibraz iptal eder; kısmi iade, eski dönem iadesi ve eski abonelik iadesi yeni aboneliği BOZMAZ', async () => {
  const now = 1_750_000_000_000;
  const futureExpiry = now + 30 * 86_400_000;
  const pastExpiry = now - 5_000;

  const tokenCurrent = 'token_void_current';
  const tokenOldSub = 'token_void_old_sub';

  const playState = {
    [tokenCurrent]: makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      basePlanId: 'monthly',
      expiryTimeMs: futureExpiry,
      latestOrderId: 'GPA.7777-0000-0000-00001..1',
      obfuscatedExternalAccountId: 'uid_void',
    }),
    [tokenOldSub]: makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
      basePlanId: 'monthly',
      expiryTimeMs: pastExpiry,
      autoRenewEnabled: false,
      latestOrderId: 'GPA.6666-0000-0000-00001',
      obfuscatedExternalAccountId: 'uid_void',
    }),
  };

  const h = createHarness({
    nowStart: now,
    playHandler: async ({ token }) => playState[token],
  });

  // Activate current subscription (renewal cycle ..1)
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 2, purchaseToken: tokenCurrent },
      },
      { id: 'msg-void-setup' },
    ),
  );
  assert.equal(h.db.read('users/uid_void/entitlements/premium').active, true);

  // 7a. One-time product voided notification -> ignored cleanly
  const rOneTime = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        voidedPurchaseNotification: {
          purchaseToken: 'one_time_tok',
          orderId: 'GPA.9999-0000',
          productType: VOIDED_PRODUCT_TYPE.ONE_TIME,
          refundType: VOIDED_REFUND_TYPE.FULL_REFUND,
        },
      },
      { id: 'msg-void-onetime' },
    ),
  );
  assert.equal(rOneTime.status, 'IGNORED_UNSUPPORTED');
  assert.equal(rOneTime.reason, 'voided_one_time_product');

  // 7b. Partial refund (refundType = 2) where Play API still reports ACTIVE -> stays active
  h.advanceNow(1000);
  const rPartial = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        voidedPurchaseNotification: {
          purchaseToken: tokenCurrent,
          orderId: 'GPA.7777-0000-0000-00001..1',
          productType: VOIDED_PRODUCT_TYPE.SUBSCRIPTION,
          refundType: VOIDED_REFUND_TYPE.QUANTITY_BASED_PARTIAL_REFUND,
        },
      },
      { id: 'msg-void-partial' },
    ),
  );
  assert.equal(rPartial.status, 'SYNCHRONIZED');
  assert.equal(rPartial.outcome, 'UPDATED_PARTIAL_REFUND_STILL_ACTIVE');
  assert.equal(h.db.read('users/uid_void/entitlements/premium').active, true);

  // 7c. Old renewal cycle order refund (..0 refunded while ..1 is still ACTIVE) -> stays active
  h.advanceNow(1000);
  const rOldCycle = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        voidedPurchaseNotification: {
          purchaseToken: tokenCurrent,
          orderId: 'GPA.7777-0000-0000-00001..0',
          productType: VOIDED_PRODUCT_TYPE.SUBSCRIPTION,
          refundType: VOIDED_REFUND_TYPE.FULL_REFUND,
        },
      },
      { id: 'msg-void-old-cycle' },
    ),
  );
  assert.equal(rOldCycle.status, 'SYNCHRONIZED');
  assert.equal(rOldCycle.outcome, 'UPDATED_OLD_ORDER_REFUND_STILL_ACTIVE');
  assert.equal(h.db.read('users/uid_void/entitlements/premium').active, true);

  // 7d. Old subscription order refunded/voided while NEW subscription is active -> MUST NOT cancel new Premium!
  h.advanceNow(1000);
  const rOldSubVoid = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        voidedPurchaseNotification: {
          purchaseToken: tokenOldSub,
          orderId: 'GPA.6666-0000-0000-00001',
          productType: VOIDED_PRODUCT_TYPE.SUBSCRIPTION,
          refundType: VOIDED_REFUND_TYPE.FULL_REFUND,
        },
      },
      { id: 'msg-void-old-sub' },
    ),
  );
  assert.equal(rOldSubVoid.status, 'IGNORED_PROTECTED');
  assert.equal(rOldSubVoid.outcome, 'IGNORED_OLD_SUBSCRIPTION_VOID');
  assert.equal(h.db.read('users/uid_void/entitlements/premium').active, true);
  assert.equal(
    h.db.read('users/uid_void/entitlements/premium').orderId,
    'GPA.7777-0000-0000-00001..1',
  );

  // 7e. Full refund / chargeback on CURRENT active subscription (Play API confirms EXPIRED) -> revokes immediately!
  h.advanceNow(1000);
  playState[tokenCurrent] = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
    basePlanId: 'monthly',
    expiryTimeMs: pastExpiry,
    autoRenewEnabled: false,
    latestOrderId: 'GPA.7777-0000-0000-00001..1',
    obfuscatedExternalAccountId: 'uid_void',
  });
  const rFullChargeback = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        voidedPurchaseNotification: {
          purchaseToken: tokenCurrent,
          orderId: 'GPA.7777-0000-0000-00001..1',
          productType: VOIDED_PRODUCT_TYPE.SUBSCRIPTION,
          refundType: VOIDED_REFUND_TYPE.FULL_REFUND,
        },
      },
      { id: 'msg-void-chargeback' },
    ),
  );
  assert.equal(rFullChargeback.status, 'SYNCHRONIZED');
  assert.equal(rFullChargeback.outcome, 'REVOKED_VOIDED_PURCHASE');
  assert.equal(h.db.read('users/uid_void/entitlements/premium').active, false);
});

// ---------------------------------------------------------------------------
// 8 & 9. Eski token bildirimi + Yeni abonelik alındıktan sonra eski aboneliğin sona ermesi
//         (including verifyPlaySubscription { merge: true } stale purchaseTokenHash scenario!)
// ---------------------------------------------------------------------------

test('8-9. Yeni abonelik (verifyPlaySubscription merge dahil) sonrası eski token EXPIRED/REVOKED bildirimi yeni Premium aboneliğini EZMEZ', async () => {
  const now = 1_750_000_000_000;
  const oldExpiry = now - 1_000;
  const newExpiry = now + 365 * 86_400_000;
  const tokenOld = 'token_old_monthly';
  const tokenNew = 'token_new_yearly';

  const playState = {
    [tokenOld]: makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      basePlanId: 'monthly',
      expiryTimeMs: now + 5 * 86_400_000,
      latestOrderId: 'GPA.OLD-1111-1111-11111',
      obfuscatedExternalAccountId: 'uid_upgrade',
    }),
    [tokenNew]: makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      basePlanId: 'yearly',
      expiryTimeMs: newExpiry,
      latestOrderId: 'GPA.NEW-2222-2222-22222',
      obfuscatedExternalAccountId: 'uid_upgrade',
    }),
  };

  const h = createHarness({
    nowStart: now,
    playHandler: async ({ token }) => playState[token],
  });

  // Step 1: Old subscription initially synced via RTDN (stores purchaseTokenHash = hash(tokenOld), lastRtdnOrderId = GPA.OLD...)
  await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 4, purchaseToken: tokenOld },
      },
      { id: 'msg-upg-1' },
    ),
  );
  assert.equal(h.db.read('users/uid_upgrade/entitlements/premium').purchaseTokenHash, hashPurchaseToken(tokenOld));

  // Step 2: Simulate untouched verifyPlaySubscription writing NEW yearly subscription with { merge: true }!
  // Notice: verifyPlaySubscription does NOT update purchaseTokenHash or lastRtdnOrderId, so old purchaseTokenHash remains on doc!
  await h.db.collection('users').doc('uid_upgrade').collection('entitlements').doc('premium').set(
    {
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: SUBSCRIPTION_PRODUCT_ID,
      basePlanId: 'yearly',
      expiryTimeMillis: newExpiry,
      autoRenewing: true,
      orderId: 'GPA.NEW-2222-2222-22222',
    },
    { merge: true },
  );
  await h.db.collection('play_purchase_tokens').doc(hashPurchaseToken(tokenNew)).set(
    { uid: 'uid_upgrade', productId: SUBSCRIPTION_PRODUCT_ID, basePlanId: 'yearly' },
    { merge: true },
  );

  // Step 3: Old monthly subscription expires and fires RTDN SUBSCRIPTION_EXPIRED (13)
  h.advanceNow(5_000);
  playState[tokenOld] = makeSubV2Response({
    subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
    basePlanId: 'monthly',
    expiryTimeMs: oldExpiry,
    autoRenewEnabled: false,
    latestOrderId: 'GPA.OLD-1111-1111-11111',
    obfuscatedExternalAccountId: 'uid_upgrade',
  });

  const rOldExpired = await h.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: tokenOld },
      },
      { id: 'msg-upg-old-expired' },
    ),
  );

  assert.equal(rOldExpired.status, 'IGNORED_PROTECTED');
  assert.equal(rOldExpired.outcome, 'IGNORED_OLD_TOKEN_INACTIVE');

  const finalEnt = h.db.read('users/uid_upgrade/entitlements/premium');
  assert.equal(finalEnt.active, true);
  assert.equal(finalEnt.basePlanId, 'yearly');
  assert.equal(finalEnt.orderId, 'GPA.NEW-2222-2222-22222');
  assert.equal(finalEnt.expiryTimeMillis, newExpiry);
});

// ---------------------------------------------------------------------------
// 10. Aynı bildirimin birden fazla kez gelmesi (Idempotency / Duplicate suppression)
// ---------------------------------------------------------------------------

test('10. Aynı bildirimin birden fazla kez gelmesi: mükerrer API çağrısı ve mükerrer yazım engellenir', async () => {
  const now = 1_750_000_000_000;
  const expiry = now + 30 * 86_400_000;
  const token = 'token_dup_001';

  const h = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        basePlanId: 'monthly',
        expiryTimeMs: expiry,
        latestOrderId: 'GPA.DUP-0001',
        obfuscatedExternalAccountId: 'uid_dup',
      }),
  });

  const evt = encodeRtdnEvent(
    {
      packageName: PACKAGE_NAME,
      eventTimeMillis: String(now),
      subscriptionNotification: { notificationType: 2, purchaseToken: token },
    },
    { id: 'msg-dup-same-id' },
  );

  const first = await h.handler(evt);
  const second = await h.handler(evt);

  assert.equal(first.status, 'SYNCHRONIZED');
  assert.equal(second.status, 'DUPLICATE_SKIPPED');
  assert.equal(h.playGetCalls, 1);
  assert.equal(h.db.entitlementWriteCount, 1);
});

// ---------------------------------------------------------------------------
// 11. Eş zamanlı bildirimler (Concurrent deliveries & out-of-order race protection)
// ---------------------------------------------------------------------------

test('11. Eş zamanlı bildirimler: aynı mesaj yarışı, eski-EXPIRED vs yeni-ACTIVE yarışı ve sırası değişmiş API yanıtı güvenle yönetilir', async () => {
  const now = 1_750_000_000_000;
  const newExpiry = now + 365 * 86_400_000;
  const tokenOld = 'token_conc_old';
  const tokenNew = 'token_conc_new';

  const h = createHarness({
    nowStart: now,
    playHandler: async ({ token }) => {
      if (token === tokenNew) {
        return makeSubV2Response({
          subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
          basePlanId: 'yearly',
          expiryTimeMs: newExpiry,
          latestOrderId: 'GPA.CONC-NEW',
          obfuscatedExternalAccountId: 'uid_conc',
        });
      }
      return makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
        basePlanId: 'monthly',
        expiryTimeMs: now - 10_000,
        autoRenewEnabled: false,
        latestOrderId: 'GPA.CONC-OLD',
        obfuscatedExternalAccountId: 'uid_conc',
      });
    },
  });

  // Race A: Simultaneous old-EXPIRED and new-ACTIVE notifications for same user
  const [resOld, resNew] = await Promise.all([
    h.handler(
      encodeRtdnEvent(
        {
          packageName: PACKAGE_NAME,
          subscriptionNotification: { notificationType: 13, purchaseToken: tokenOld },
        },
        { id: 'msg-conc-old' },
      ),
    ),
    h.handler(
      encodeRtdnEvent(
        {
          packageName: PACKAGE_NAME,
          subscriptionNotification: { notificationType: 4, purchaseToken: tokenNew },
        },
        { id: 'msg-conc-new' },
      ),
    ),
  ]);

  assert.ok(['SYNCHRONIZED', 'IGNORED_PROTECTED'].includes(resOld.status));
  assert.equal(resNew.status, 'SYNCHRONIZED');
  const afterRaceA = h.db.read('users/uid_conc/entitlements/premium');
  assert.equal(afterRaceA.active, true);
  assert.equal(afterRaceA.orderId, 'GPA.CONC-NEW');

  // Race B: Exact same message delivered simultaneously twice
  const dupEvt = encodeRtdnEvent(
    {
      packageName: PACKAGE_NAME,
      subscriptionNotification: { notificationType: 2, purchaseToken: tokenNew },
    },
    { id: 'msg-conc-dup-race' },
  );
  const [d1, d2] = await Promise.all([h.handler(dupEvt), h.handler(dupEvt)]);
  const statuses = [d1.status, d2.status].sort();
  assert.deepEqual(statuses, ['DUPLICATE_SKIPPED', 'SYNCHRONIZED']);

  // Race C: Out-of-order stale snapshot (older renewal cycle GPA.CONC-NEW vs already-committed GPA.CONC-NEW..1)
  const h2 = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_ON_HOLD',
        basePlanId: 'yearly',
        expiryTimeMs: newExpiry,
        latestOrderId: 'GPA.CONC-NEW..0',
        obfuscatedExternalAccountId: 'uid_race_c',
      }),
  });
  h2.db.seed('users/uid_race_c/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'yearly',
    expiryTimeMillis: newExpiry + 30 * 86_400_000,
    orderId: 'GPA.CONC-NEW..1',
    purchaseTokenHash: hashPurchaseToken(tokenNew),
    lastRtdnOrderId: 'GPA.CONC-NEW..1',
    lastRtdnFetchedAtMillis: now + 5000,
  });

  const rStaleSeq = await h2.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 5, purchaseToken: tokenNew },
      },
      { id: 'msg-race-c-stale' },
    ),
  );
  assert.equal(rStaleSeq.status, 'IGNORED_PROTECTED');
  assert.equal(rStaleSeq.outcome, 'IGNORED_STALE_RENEWAL_SEQUENCE');
  assert.equal(h2.db.read('users/uid_race_c/entitlements/premium').active, true);
});

// ---------------------------------------------------------------------------
// 12. Geçici API ve Firestore hataları (retry: true) vs Kalıcı hatalar (ACK)
// ---------------------------------------------------------------------------

test('12. Geçici Play API / Firestore hataları retry için fırlatılır ve sonraki denemede başarıyla tamamlanır; kalıcı hatalar retry döngüsüne girmez', async () => {
  const now = 1_750_000_000_000;
  const expiry = now + 30 * 86_400_000;
  const token = 'token_retry_001';

  // Error classifier assertions
  assert.equal(isTransientRtdnError({ response: { status: 503 }, message: 'Service Unavailable' }), true);
  assert.equal(isTransientRtdnError({ response: { status: 429 }, message: 'Rate limited' }), true);
  assert.equal(isTransientRtdnError({ code: 'ETIMEDOUT', message: 'connect ETIMEDOUT' }), true);
  assert.equal(isTransientRtdnError({ code: 10, message: 'ABORTED' }), true);
  assert.equal(isTransientRtdnError({ code: 'unavailable', message: 'Firestore unavailable' }), true);
  assert.equal(isTransientRtdnError({ response: { status: 404 }, message: 'Not Found' }), false);
  assert.equal(isTransientRtdnError({ response: { status: 400 }, message: 'Bad Request' }), false);
  assert.equal(isTransientRtdnError({ code: 7, message: 'PERMISSION_DENIED' }), false);

  let playAttempt = 0;
  const h = createHarness({
    nowStart: now,
    playHandler: async () => {
      playAttempt += 1;
      if (playAttempt === 1) {
        const err = new Error('Google Play API temporarily unavailable');
        err.response = { status: 503 };
        throw err;
      }
      return makeSubV2Response({
        basePlanId: 'monthly',
        expiryTimeMs: expiry,
        latestOrderId: 'GPA.RETRY-0001',
        obfuscatedExternalAccountId: 'uid_retry',
      });
    },
  });

  const evt = encodeRtdnEvent(
    {
      packageName: PACKAGE_NAME,
      subscriptionNotification: { notificationType: 2, purchaseToken: token },
    },
    { id: 'msg-retry-001' },
  );

  // Attempt 1: Transient Play API 503 -> must rethrow (for Pub/Sub retry: true) and NOT mark dedup processed
  await assert.rejects(() => h.handler(evt), /temporarily unavailable/i);
  assert.equal(h.db.read('play_rtdn_events/msg_msg-retry-001'), null);

  // Attempt 2: Transient Firestore ABORTED -> must rethrow and NOT mark dedup processed
  const fsErr = new Error('Transaction aborted due to contention');
  fsErr.code = 10;
  h.db.failNextTransactionWith(fsErr);
  await assert.rejects(() => h.handler(evt), /Transaction aborted/i);
  assert.equal(h.db.read('play_rtdn_events/msg_msg-retry-001'), null);

  // Attempt 3: Succeeds cleanly!
  const okRes = await h.handler(evt);
  assert.equal(okRes.status, 'SYNCHRONIZED');
  assert.equal(h.db.read('users/uid_retry/entitlements/premium').active, true);
  assert.equal(h.db.read('play_rtdn_events/msg_msg-retry-001').status, 'PROCESSED');

  // Permanent 404 error -> ACKed without throwing (prevents infinite retry storm)
  const hPerm = createHarness({
    nowStart: now,
    playHandler: async () => {
      const err = new Error('Purchase token not found');
      err.response = { status: 404 };
      throw err;
    },
  });
  const permRes = await hPerm.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: 'token_gone_404' },
      },
      { id: 'msg-perm-404' },
    ),
  );
  assert.equal(permRes.status, 'PERMANENT_ERROR_ACKED');

  // Ancient event (>24h old) -> safely dropped without throwing
  const expiredEventRes = await hPerm.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 2, purchaseToken: 'token_ancient' },
      },
      { id: 'msg-ancient', time: new Date(now - 30 * 60 * 60 * 1000).toISOString() },
    ),
  );
  assert.equal(expiredEventRes.status, 'DROPPED_EXPIRED_EVENT');
});

// ---------------------------------------------------------------------------
// 13. Eski Firestore Premium belgeleriyle uyumluluk (purchaseTokenHash yok)
// ---------------------------------------------------------------------------

test('13. Eski Firestore Premium belgeleri (purchaseTokenHash yok): belirsiz sahiplilikte aktif Premium korunur; eşleşen orderId veya aktif yenileme güvenle işlenir', async () => {
  const now = 1_750_000_000_000;
  const futureExpiry = now + 20 * 86_400_000;
  const pastExpiry = now - 5_000;

  // Case 13a: Legacy doc WITHOUT purchaseTokenHash AND WITHOUT orderId -> inactive RTDN MUST NOT cancel active Premium
  const hUncertain = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
        basePlanId: 'monthly',
        expiryTimeMs: pastExpiry,
        autoRenewEnabled: false,
        latestOrderId: 'GPA.UNKNOWN-1',
        obfuscatedExternalAccountId: 'uid_legacy_a',
      }),
  });
  hUncertain.db.seed('users/uid_legacy_a/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    productId: SUBSCRIPTION_PRODUCT_ID,
    basePlanId: 'monthly',
    expiryTimeMillis: futureExpiry,
    autoRenewing: true,
    orderId: '',
  });

  const rUncertain = await hUncertain.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: 'token_legacy_unknown' },
      },
      { id: 'msg-legacy-uncertain' },
    ),
  );
  assert.equal(rUncertain.status, 'IGNORED_PROTECTED');
  assert.equal(rUncertain.outcome, 'IGNORED_UNCERTAIN_LEGACY_OWNERSHIP');
  assert.equal(hUncertain.db.read('users/uid_legacy_a/entitlements/premium').active, true);

  // Case 13b: Legacy doc WITHOUT purchaseTokenHash, WITH matching orderId -> genuine expiration applies & backfills hash
  const hMatch = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
        basePlanId: 'monthly',
        expiryTimeMs: pastExpiry,
        autoRenewEnabled: false,
        latestOrderId: 'GPA.LEGACY-MATCH..0',
        obfuscatedExternalAccountId: 'uid_legacy_b',
      }),
  });
  hMatch.db.seed('users/uid_legacy_b/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    productId: SUBSCRIPTION_PRODUCT_ID,
    basePlanId: 'monthly',
    expiryTimeMillis: futureExpiry,
    autoRenewing: true,
    orderId: 'GPA.LEGACY-MATCH',
  });

  const rMatch = await hMatch.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: 'token_legacy_match' },
      },
      { id: 'msg-legacy-match' },
    ),
  );
  assert.equal(rMatch.status, 'SYNCHRONIZED');
  assert.equal(hMatch.db.read('users/uid_legacy_b/entitlements/premium').active, false);
  assert.equal(
    hMatch.db.read('users/uid_legacy_b/entitlements/premium').purchaseTokenHash,
    hashPurchaseToken('token_legacy_match'),
  );

  // Case 13c: Legacy doc WITHOUT purchaseTokenHash & orderId + ACTIVE renewal -> updates and backfills purchaseTokenHash
  const hBackfill = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
        basePlanId: 'yearly',
        expiryTimeMs: now + 365 * 86_400_000,
        latestOrderId: 'GPA.LEGACY-RENEW..0',
        obfuscatedExternalAccountId: 'uid_legacy_c',
      }),
  });
  hBackfill.db.seed('users/uid_legacy_c/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'yearly',
    expiryTimeMillis: futureExpiry,
    orderId: '',
  });

  const rBackfill = await hBackfill.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 2, purchaseToken: 'token_legacy_backfill' },
      },
      { id: 'msg-legacy-backfill' },
    ),
  );
  assert.equal(rBackfill.status, 'SYNCHRONIZED');
  assert.equal(rBackfill.outcome, 'UPDATED_ACTIVE_LEGACY_BACKFILLED');
  assert.equal(
    hBackfill.db.read('users/uid_legacy_c/entitlements/premium').purchaseTokenHash,
    hashPurchaseToken('token_legacy_backfill'),
  );
});

// ---------------------------------------------------------------------------
// 14. Google Play RTDN test bildirimi + orderId parser + index.js koruma doğrulaması
// ---------------------------------------------------------------------------

test('14. Google Play RTDN test bildirimi temiz işlenir (API/Firestore yazımı yok) ve verifyPlaySubscription korunur', async () => {
  const h = createHarness({
    playHandler: async () => {
      throw new Error('Play API should NOT be called for testNotification');
    },
  });

  const res = await h.handler(
    encodeRtdnEvent(
      {
        version: '1.0',
        packageName: PACKAGE_NAME,
        eventTimeMillis: String(Date.now()),
        testNotification: { version: '1.0' },
      },
      { id: 'msg-play-test-1' },
    ),
  );

  assert.equal(res.status, 'TEST_NOTIFICATION_ACK');
  assert.equal(res.version, '1.0');
  assert.equal(h.playGetCalls, 0);
  assert.equal(h.db.docs.size, 0);

  // Order ID canonical parsing checks
  assert.equal(extractBaseOrderId('GPA.1234-5678-9012-34567..2'), 'GPA.1234-5678-9012-34567');
  assert.equal(extractOrderRenewalSeq('GPA.1234-5678-9012-34567'), 0);
  assert.equal(extractOrderRenewalSeq('GPA.1234-5678-9012-34567..0'), 1);
  assert.equal(extractOrderRenewalSeq('GPA.1234-5678-9012-34567..2'), 3);

  // Verify functions/index.js keeps verifyPlaySubscription untouched & enables retry: true on playRtdnWebhook
  const indexSource = fs.readFileSync(path.join(__dirname, 'index.js'), 'utf8');
  assert.match(indexSource, /exports\.verifyPlaySubscription\s*=\s*onRequest\(/);
  assert.match(indexSource, /exports\.playRtdnWebhook\s*=\s*onMessagePublished\(\s*\{[\s\S]*?retry:\s*true[\s\S]*?\}/);
  assert.match(indexSource, /require\('\.\/playRtdn'\)/);
});

test('15. Ek kenar durumları: SUBSCRIPTION_REVOKED (12), süresi dolmuş CANCELED, PAUSED, farklı orderId eski belge koruması ve aynı sipariş eski snapshot yarışı', async () => {
  const now = 1_750_000_000_000;
  const pastExpiry = now - 5_000;
  const futureExpiry = now + 15 * 86_400_000;

  // 15a. SUBSCRIPTION_REVOKED (notificationType = 12) on same subscription -> revokes immediately
  const tokenRev = 'token_revoked_12';
  const hRev = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
        basePlanId: 'monthly',
        expiryTimeMs: pastExpiry,
        autoRenewEnabled: false,
        latestOrderId: 'GPA.REV-1200',
        obfuscatedExternalAccountId: 'uid_rev12',
      }),
  });
  hRev.db.seed('users/uid_rev12/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'monthly',
    expiryTimeMillis: futureExpiry,
    orderId: 'GPA.REV-1200',
    purchaseTokenHash: hashPurchaseToken(tokenRev),
    lastRtdnOrderId: 'GPA.REV-1200',
  });
  const rRev = await hRev.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 12, purchaseToken: tokenRev },
      },
      { id: 'msg-rev-12' },
    ),
  );
  assert.equal(rRev.status, 'SYNCHRONIZED');
  assert.equal(hRev.db.read('users/uid_rev12/entitlements/premium').active, false);

  // 15b. SUBSCRIPTION_CANCELED with past expiry & SUBSCRIPTION_PAUSED -> both inactive
  const parsedExpiredCancel = parseRtdnSubscriptionV2Response(
    makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_CANCELED',
      basePlanId: 'yearly',
      expiryTimeMs: pastExpiry,
      autoRenewEnabled: false,
    }).data,
    { nowMs: now },
  );
  assert.equal(parsedExpiredCancel.active, false);

  const parsedPaused = parseRtdnSubscriptionV2Response(
    makeSubV2Response({
      subscriptionState: 'SUBSCRIPTION_STATE_PAUSED',
      basePlanId: 'monthly',
      expiryTimeMs: futureExpiry,
      autoRenewEnabled: true,
    }).data,
    { nowMs: now },
  );
  assert.equal(parsedPaused.active, false);

  // 15c. Legacy doc WITHOUT purchaseTokenHash, WITH DIFFERENT orderId -> old token expired RTDN blocked
  const hLegacyDiff = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_EXPIRED',
        basePlanId: 'monthly',
        expiryTimeMs: pastExpiry,
        autoRenewEnabled: false,
        latestOrderId: 'GPA.OLD-LEGACY',
        obfuscatedExternalAccountId: 'uid_leg_diff',
      }),
  });
  hLegacyDiff.db.seed('users/uid_leg_diff/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'yearly',
    expiryTimeMillis: futureExpiry,
    orderId: 'GPA.NEW-LEGACY',
  });
  const rLegacyDiff = await hLegacyDiff.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 13, purchaseToken: 'token_old_leg' },
      },
      { id: 'msg-leg-diff' },
    ),
  );
  assert.equal(rLegacyDiff.status, 'IGNORED_PROTECTED');
  assert.equal(rLegacyDiff.outcome, 'IGNORED_OLD_TOKEN_INACTIVE');
  assert.equal(hLegacyDiff.db.read('users/uid_leg_diff/entitlements/premium').active, true);

  // 15d. Same token & same orderId, older API fetch snapshot arrives after fresher RTDN commit -> blocked
  const tokenSameRace = 'token_same_order_race';
  const hFetchRace = createHarness({
    nowStart: now,
    playHandler: async () =>
      makeSubV2Response({
        subscriptionState: 'SUBSCRIPTION_STATE_ON_HOLD',
        basePlanId: 'monthly',
        expiryTimeMs: futureExpiry,
        latestOrderId: 'GPA.SAME-RACE',
        obfuscatedExternalAccountId: 'uid_same_race',
      }),
  });
  hFetchRace.db.seed('users/uid_same_race/entitlements/premium', {
    active: true,
    subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
    basePlanId: 'monthly',
    expiryTimeMillis: futureExpiry,
    orderId: 'GPA.SAME-RACE',
    purchaseTokenHash: hashPurchaseToken(tokenSameRace),
    lastRtdnOrderId: 'GPA.SAME-RACE',
    lastRtdnFetchedAtMillis: now + 2_000,
  });
  const rFetchRace = await hFetchRace.handler(
    encodeRtdnEvent(
      {
        packageName: PACKAGE_NAME,
        subscriptionNotification: { notificationType: 5, purchaseToken: tokenSameRace },
      },
      { id: 'msg-same-race' },
    ),
  );
  assert.equal(rFetchRace.status, 'IGNORED_PROTECTED');
  assert.equal(rFetchRace.outcome, 'IGNORED_STALE_CONCURRENT_SNAPSHOT');
  assert.equal(hFetchRace.db.read('users/uid_same_race/entitlements/premium').active, true);
});

