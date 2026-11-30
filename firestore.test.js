const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');
const { readFileSync } = require('node:fs');
const { test, before, after, beforeEach } = require('node:test');

const PROJECT_ID = 'gen-lang-client-0649889808';
const DATABASE_ID = 'ai-studio-android-soykenpl-53c6cd02-d945-4e02-aa9f-5926a37a6c5f';

let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: readFileSync('firestore.rules', 'utf8'),
      host: '127.0.0.1',
      port: 8085,
    },
  });
});

beforeEach(async () => {
  await testEnv.clearFirestore();
});

after(async () => {
  await testEnv.cleanup();
});

function dbFor(context) {
  return context.firestore(DATABASE_ID);
}

test('unauthenticated users cannot read or write premium entitlements', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('users/alice/entitlements/premium').set({
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: 'soyken_premium',
      basePlanId: 'yearly',
      expiryTimeMillis: Date.now() + 86400000,
      autoRenewing: true,
    });
  });

  const anonDb = dbFor(testEnv.unauthenticatedContext());
  await assertFails(anonDb.doc('users/alice/entitlements/premium').get());
  await assertFails(
    anonDb.doc('users/alice/entitlements/premium').set({
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: 'soyken_premium',
      basePlanId: 'monthly',
      expiryTimeMillis: Date.now() + 86400000,
      autoRenewing: true,
    }),
  );
});

test('authenticated owner can read own server-verified premium entitlement', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('users/alice/entitlements/premium').set({
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: 'soyken_premium',
      basePlanId: 'monthly',
      expiryTimeMillis: Date.now() + 86400000,
      autoRenewing: true,
    });
  });

  const aliceDb = dbFor(testEnv.authenticatedContext('alice'));
  await assertSucceeds(aliceDb.doc('users/alice/entitlements/premium').get());
  await assertSucceeds(aliceDb.collection('users/alice/entitlements').get());
});

test('authenticated user cannot read another user entitlement or arbitrary entitlement doc', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('users/bob/entitlements/premium').set({
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: 'soyken_premium',
      basePlanId: 'yearly',
      expiryTimeMillis: Date.now() + 86400000,
      autoRenewing: true,
    });
  });

  const aliceDb = dbFor(testEnv.authenticatedContext('alice'));
  await assertFails(aliceDb.doc('users/bob/entitlements/premium').get());
  await assertFails(aliceDb.collection('users/bob/entitlements').get());
  await assertFails(aliceDb.doc('users/alice/entitlements/other').get());
});

test('authenticated user cannot spoof, create, update, or delete own premium entitlement', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('users/alice/entitlements/premium').set({
      active: false,
      subscriptionState: 'INACTIVE',
      productId: 'soyken_premium',
      basePlanId: '',
      expiryTimeMillis: 0,
      autoRenewing: false,
    });
  });

  const aliceDb = dbFor(testEnv.authenticatedContext('alice'));
  await assertFails(
    aliceDb.doc('users/alice/entitlements/premium').update({ active: true }),
  );
  await assertFails(
    aliceDb.doc('users/alice/entitlements/premium').set({
      active: true,
      subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE',
      productId: 'soyken_premium',
      basePlanId: 'yearly',
      expiryTimeMillis: Date.now() + 999999999,
      autoRenewing: true,
    }),
  );
  await assertFails(aliceDb.doc('users/alice/entitlements/premium').delete());
});

test('play_purchase_tokens collection is strictly inaccessible to all clients', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('play_purchase_tokens/hash123').set({
      uid: 'alice',
      productId: 'soyken_premium',
      basePlanId: 'monthly',
    });
  });

  const anonDb = dbFor(testEnv.unauthenticatedContext());
  const aliceDb = dbFor(testEnv.authenticatedContext('alice'));

  await assertFails(anonDb.doc('play_purchase_tokens/hash123').get());
  await assertFails(aliceDb.doc('play_purchase_tokens/hash123').get());
  await assertFails(
    aliceDb.doc('play_purchase_tokens/hash123').set({
      uid: 'alice',
      productId: 'soyken_premium',
      basePlanId: 'yearly',
    }),
  );
});

// -----------------------------------------------------------------------------
// Soyken Play - Watch Party ("Birlikte Izle") Firestore Rules Tests
// -----------------------------------------------------------------------------

async function seedWatchPartyRoom(roomId = 'room_abc') {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc(`watch_party_rooms/${roomId}`).set({
      roomCode: 'AB23CD',
      hostId: 'alice',
      hostDisplayName: 'Alice',
      status: 'ACTIVE',
      contentId: 'wp_live_tv_1234',
      contentType: 'LIVE_TV',
      contentTitle: 'TRT 1',
      normalizedTitle: 'trt 1',
      tvgId: 'trt1.tr',
      categoryHint: 'Ulusal',
      maxParticipants: 10,
      participantCount: 2,
    });
    await adminDb.doc(`watch_party_rooms/${roomId}/participants/alice`).set({
      displayName: 'Alice',
      role: 'HOST',
      isConnected: true,
    });
    await adminDb.doc(`watch_party_rooms/${roomId}/participants/bob`).set({
      displayName: 'Bob',
      role: 'MEMBER',
      isConnected: true,
    });
    await adminDb.doc(`watch_party_rooms/${roomId}/messages/msg1`).set({
      roomId,
      senderUid: 'alice',
      senderName: 'Alice',
      senderRole: 'HOST',
      text: 'Selam!',
    });
    await adminDb.doc('watch_party_room_codes/AB23CD').set({
      roomId,
      hostId: 'alice',
      active: true,
    });
    await adminDb.doc('watch_party_rate_limits/join_fail_charlie').set({
      count: 3,
      lockedUntilMs: 0,
    });
  });
}

test('unauthenticated and anonymous users cannot read or write Watch Party rooms, participants, or messages', async () => {
  await seedWatchPartyRoom('room_sec1');

  const unauthDb = dbFor(testEnv.unauthenticatedContext());
  const anonAuthDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'anonymous' },
    }),
  );

  for (const db of [unauthDb, anonAuthDb]) {
    await assertFails(db.doc('watch_party_rooms/room_sec1').get());
    await assertFails(db.collection('watch_party_rooms').get());
    await assertFails(db.collection('watch_party_rooms/room_sec1/participants').get());
    await assertFails(db.collection('watch_party_rooms/room_sec1/messages').get());
    await assertFails(
      db.doc('watch_party_rooms/room_sec1/messages/evil').set({
        roomId: 'room_sec1',
        senderUid: 'alice',
        senderName: 'Anon',
        text: 'blocked',
      }),
    );
  }
});

test('non-member authenticated user cannot read, list, or modify Watch Party room data', async () => {
  await seedWatchPartyRoom('room_sec2');

  const charlieDb = dbFor(
    testEnv.authenticatedContext('charlie', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  await assertFails(charlieDb.doc('watch_party_rooms/room_sec2').get());
  await assertFails(charlieDb.collection('watch_party_rooms').get());
  await assertFails(charlieDb.doc('watch_party_rooms/room_sec2/participants/alice').get());
  await assertFails(charlieDb.collection('watch_party_rooms/room_sec2/participants').get());
  await assertFails(charlieDb.collection('watch_party_rooms/room_sec2/messages').get());
  await assertFails(
    charlieDb.doc('watch_party_rooms/room_sec2/participants/charlie').set({
      displayName: 'Charlie',
      role: 'MEMBER',
      isConnected: true,
    }),
  );
});

test('verified Watch Party member can read room, participants, and messages, but cannot list rooms or write directly', async () => {
  await seedWatchPartyRoom('room_sec3');

  const bobDb = dbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  // Allowed reads for verified participant
  await assertSucceeds(bobDb.doc('watch_party_rooms/room_sec3').get());
  await assertSucceeds(bobDb.collection('watch_party_rooms/room_sec3/participants').get());
  await assertSucceeds(bobDb.collection('watch_party_rooms/room_sec3/messages').get());

  // Denied enumeration & all direct client writes (server-only mutations via Cloud Functions)
  await assertFails(bobDb.collection('watch_party_rooms').get());
  await assertFails(bobDb.doc('watch_party_rooms/room_sec3').update({ hostId: 'bob' }));
  await assertFails(
    bobDb.doc('watch_party_rooms/room_sec3/participants/bob').update({ role: 'HOST' }),
  );
  await assertFails(
    bobDb.doc('watch_party_rooms/room_sec3/messages/direct1').set({
      roomId: 'room_sec3',
      senderUid: 'bob',
      senderName: 'Bob',
      text: 'bypass attempt',
    }),
  );
  await assertFails(bobDb.doc('watch_party_rooms/room_sec3/messages/msg1').delete());
});

test('server-only watch_party_room_codes and watch_party_rate_limits collections are inaccessible to all clients', async () => {
  await seedWatchPartyRoom('room_sec4');

  const aliceDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  await assertFails(aliceDb.doc('watch_party_room_codes/AB23CD').get());
  await assertFails(aliceDb.collection('watch_party_room_codes').get());
  await assertFails(
    aliceDb.doc('watch_party_room_codes/ZZZZZZ').set({ roomId: 'fake', active: true }),
  );
  await assertFails(aliceDb.doc('watch_party_rate_limits/join_fail_charlie').get());
  await assertFails(aliceDb.doc('watch_party_rate_limits/join_fail_charlie').delete());
});

test('closed Watch Party room denies read access to room, participants, and messages even for former members', async () => {
  await seedWatchPartyRoom('room_closed_1');

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('watch_party_rooms/room_closed_1').update({
      status: 'CLOSED',
    });
  });

  const aliceDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const bobDb = dbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const charlieDb = dbFor(
    testEnv.authenticatedContext('charlie', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  for (const db of [aliceDb, bobDb, charlieDb]) {
    await assertFails(db.doc('watch_party_rooms/room_closed_1').get());
    await assertFails(db.doc('watch_party_rooms/room_closed_1/participants/alice').get());
    await assertFails(db.collection('watch_party_rooms/room_closed_1/participants').get());
    await assertFails(db.doc('watch_party_rooms/room_closed_1/messages/msg1').get());
    await assertFails(db.collection('watch_party_rooms/room_closed_1/messages').get());
  }
});

test('CLOSING Watch Party room immediately denies read access to host, members, and outsiders', async () => {
  await seedWatchPartyRoom('room_closing_1');

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = dbFor(ctx);
    await adminDb.doc('watch_party_rooms/room_closing_1').update({
      status: 'CLOSING',
    });
    await adminDb.doc('watch_party_cleanup_tasks/close_room_closing_1').set({
      taskType: 'CLOSE_ROOM',
      roomId: 'room_closing_1',
      status: 'PENDING',
    });
  });

  const aliceDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const bobDb = dbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const charlieDb = dbFor(
    testEnv.authenticatedContext('charlie', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  for (const db of [aliceDb, bobDb, charlieDb]) {
    await assertFails(db.doc('watch_party_rooms/room_closing_1').get());
    await assertFails(db.collection('watch_party_rooms/room_closing_1/participants').get());
    await assertFails(db.collection('watch_party_rooms/room_closing_1/messages').get());
    await assertFails(db.doc('watch_party_cleanup_tasks/close_room_closing_1').get());
    await assertFails(db.collection('watch_party_cleanup_tasks').get());
    await assertFails(
      db.doc('watch_party_cleanup_tasks/close_room_closing_1').delete(),
    );
  }
});

test('missing or empty firebase.sign_in_provider claim is denied fail-closed for Watch Party while real Google users succeed', async () => {
  await seedWatchPartyRoom('room_provider_check');

  const missingFirebaseDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: null,
    }),
  );
  const missingProviderDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: {},
    }),
  );
  const emptyProviderDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: '' },
    }),
  );
  const validGoogleDb = dbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  for (const db of [missingFirebaseDb, missingProviderDb, emptyProviderDb]) {
    await assertFails(db.doc('watch_party_rooms/room_provider_check').get());
    await assertFails(db.collection('watch_party_rooms/room_provider_check/participants').get());
    await assertFails(db.collection('watch_party_rooms/room_provider_check/messages').get());
  }

  await assertSucceeds(validGoogleDb.doc('watch_party_rooms/room_provider_check').get());
  await assertSucceeds(
    validGoogleDb.collection('watch_party_rooms/room_provider_check/participants').get(),
  );
  await assertSucceeds(
    validGoogleDb.collection('watch_party_rooms/room_provider_check/messages').get(),
  );
});



