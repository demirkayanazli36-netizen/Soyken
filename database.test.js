const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');
const { readFileSync } = require('node:fs');
const { test, before, after, beforeEach } = require('node:test');

const PROJECT_ID = 'gen-lang-client-0649889808';
const DATABASE_NAME = 'gen-lang-client-0649889808-default-rtdb';

let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    database: {
      rules: readFileSync('database.rules.json', 'utf8'),
      host: '127.0.0.1',
      port: 9000,
    },
  });
});

beforeEach(async () => {
  await testEnv.clearDatabase();
});

after(async () => {
  await testEnv.cleanup();
});

function rtdbFor(context) {
  return context.database(`http://127.0.0.1:9000?ns=${DATABASE_NAME}`);
}

async function seedRoomRtdb(roomId = 'room_rtdb_1') {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminRtdb = rtdbFor(ctx);
    await adminRtdb.ref(`watch_party_rtdb/rooms/${roomId}`).set({
      meta: {
        status: 'ACTIVE',
        hostId: 'alice',
        createdAt: Date.now(),
      },
      members: {
        alice: true,
        bob: true,
      },
      playbackState: {
        roomId,
        contentId: 'wp_vod_1',
        contentType: 'VOD',
        playbackPosition: 12000,
        isPlaying: true,
        playbackSpeed: 1.0,
        serverTimestamp: 1700000000000,
        liveOffset: 0,
        commandSequence: 1,
        hostId: 'alice',
        action: 'PLAY',
      },
      synchronizationEvents: {
        evt1: {
          roomId,
          action: 'PLAY',
          commandSequence: 1,
          actorUid: 'alice',
          targetPositionMs: 12000,
          serverTimestamp: 1700000000000,
        },
      },
    });
  });
}

test('unauthenticated and anonymous users cannot read or write any RTDB Watch Party path', async () => {
  await seedRoomRtdb('room_unauth');

  const unauthRtdb = rtdbFor(testEnv.unauthenticatedContext());
  const anonRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'anonymous' },
    }),
  );

  for (const db of [unauthRtdb, anonRtdb]) {
    await assertFails(db.ref('watch_party_rtdb/rooms/room_unauth/playbackState').get());
    await assertFails(db.ref('watch_party_rtdb/rooms/room_unauth/synchronizationEvents').get());
    await assertFails(db.ref('watch_party_rtdb/rooms/room_unauth/presence').get());
    await assertFails(
      db.ref('watch_party_rtdb/rooms/room_unauth/presence/alice').set({
        online: true,
        connectedAt: Date.now(),
        lastSeenAt: Date.now(),
        connectionState: 'ONLINE',
      }),
    );
  }
});

test('non-member authenticated user cannot read playbackState or write presence/members', async () => {
  await seedRoomRtdb('room_nonmember');

  const charlieRtdb = rtdbFor(
    testEnv.authenticatedContext('charlie', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  await assertFails(charlieRtdb.ref('watch_party_rtdb/rooms/room_nonmember/playbackState').get());
  await assertFails(
    charlieRtdb.ref('watch_party_rtdb/rooms/room_nonmember/synchronizationEvents').get(),
  );
  await assertFails(charlieRtdb.ref('watch_party_rtdb/rooms/room_nonmember/presence').get());
  await assertFails(charlieRtdb.ref('watch_party_rtdb/rooms/room_nonmember/members/charlie').set(true));
  await assertFails(
    charlieRtdb.ref('watch_party_rtdb/rooms/room_nonmember/presence/charlie').set({
      online: true,
      connectedAt: Date.now(),
      lastSeenAt: Date.now(),
      connectionState: 'ONLINE',
    }),
  );
});

test('verified room members can read playbackState and synchronizationEvents, but CANNOT write them (server-only)', async () => {
  await seedRoomRtdb('room_server_only');

  const aliceRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const bobRtdb = rtdbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  // Members can read playbackState, synchronizationEvents, presence, members
  await assertSucceeds(aliceRtdb.ref('watch_party_rtdb/rooms/room_server_only/playbackState').get());
  await assertSucceeds(bobRtdb.ref('watch_party_rtdb/rooms/room_server_only/playbackState').get());
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_server_only/synchronizationEvents').get(),
  );

  // Even the host (alice) CANNOT write directly to playbackState, synchronizationEvents, or members
  await assertFails(
    aliceRtdb.ref('watch_party_rtdb/rooms/room_server_only/playbackState').update({
      isPlaying: false,
      commandSequence: 99,
    }),
  );
  await assertFails(
    aliceRtdb.ref('watch_party_rtdb/rooms/room_server_only/synchronizationEvents/evt2').set({
      action: 'PAUSE',
      commandSequence: 2,
    }),
  );
  await assertFails(
    aliceRtdb.ref('watch_party_rtdb/rooms/room_server_only/members/charlie').set(true),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_server_only/playbackState/isPlaying').set(false),
  );
});

test('verified member can manage ONLY their own valid presence and connectionStatus nodes', async () => {
  await seedRoomRtdb('room_presence');

  const bobRtdb = rtdbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  const now = Date.now();

  // Valid self presence write succeeds
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/bob').set({
      online: true,
      connectedAt: now,
      lastSeenAt: now,
      connectionState: 'ONLINE',
    }),
  );

  // Valid self disconnect update succeeds
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/bob').update({
      online: false,
      lastSeenAt: now + 5000,
      connectionState: 'OFFLINE',
    }),
  );

  // Valid self connectionStatus write succeeds
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/connectionStatus/bob').set({
      state: 'ONLINE',
      updatedAt: now,
    }),
  );

  // Cannot write another member's presence or connectionStatus
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/alice').set({
      online: false,
      connectedAt: now,
      lastSeenAt: now,
      connectionState: 'OFFLINE',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/connectionStatus/alice').set({
      state: 'OFFLINE',
      updatedAt: now,
    }),
  );

  // Schema validation rejects unknown extra fields or invalid connectionState values
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/bob').set({
      online: true,
      lastSeenAt: now,
      connectionState: 'ONLINE',
      injectedField: 'evil',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/bob').set({
      online: true,
      lastSeenAt: now,
      connectionState: 'HACKED',
    }),
  );
  // Zero/negative timestamps and URL smuggling fields are rejected
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/presence/bob').set({
      online: true,
      lastSeenAt: 0,
      connectionState: 'ONLINE',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_presence/connectionStatus/bob').set({
      state: 'ONLINE',
      updatedAt: now,
      streamUrl: 'https://secret.example/live.m3u8',
    }),
  );
});

test('closed or removed RTDB Watch Party room denies all reads, meta access, and lingering onDisconnect writes', async () => {
  await seedRoomRtdb('room_closed_rtdb');

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminRtdb = rtdbFor(ctx);
    await adminRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/meta').set({
      status: 'CLOSED',
      hostId: 'alice',
    });
  });

  const aliceRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const bobRtdb = rtdbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );

  // Closed meta/status blocks reads and writes even while members/alice is still true
  await assertFails(aliceRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/meta').get());
  await assertFails(
    aliceRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/meta/status').set('ACTIVE'),
  );
  await assertFails(aliceRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/playbackState').get());
  await assertFails(bobRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/presence').get());
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/presence/bob').set({
      online: false,
      lastSeenAt: Date.now(),
      connectionState: 'OFFLINE',
    }),
  );

  // Completely removed room node also blocks lingering onDisconnect writes (cannot resurrect node)
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminRtdb = rtdbFor(ctx);
    await adminRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb').remove();
  });

  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/presence/bob').set({
      online: false,
      lastSeenAt: Date.now(),
      connectionState: 'OFFLINE',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_closed_rtdb/connectionStatus/bob').set({
      state: 'OFFLINE',
      updatedAt: Date.now(),
    }),
  );
});

test('RTDB room without meta or with meta/status=CLOSING denies all reads and writes fail-closed', async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminRtdb = rtdbFor(ctx);
    // Room completely missing meta
    await adminRtdb.ref('watch_party_rtdb/rooms/room_no_meta').set({
      members: { alice: true, bob: true },
      playbackState: {
        roomId: 'room_no_meta',
        contentId: 'wp_vod_1',
        commandSequence: 1,
        hostId: 'alice',
        action: 'PLAY',
      },
    });
    // Room with meta present but status=CLOSING
    await adminRtdb.ref('watch_party_rtdb/rooms/room_closing_rtdb').set({
      meta: { status: 'CLOSING', hostId: 'alice', createdAt: Date.now() },
      members: { alice: true, bob: true },
      playbackState: {
        roomId: 'room_closing_rtdb',
        contentId: 'wp_vod_1',
        commandSequence: 1,
        hostId: 'alice',
        action: 'PLAY',
      },
    });
  });

  const aliceRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const now = Date.now();

  for (const roomId of ['room_no_meta', 'room_closing_rtdb']) {
    await assertFails(aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/members`).get());
    await assertFails(aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/playbackState`).get());
    await assertFails(
      aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/synchronizationEvents`).get(),
    );
    await assertFails(aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/presence`).get());
    await assertFails(aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/connectionStatus`).get());
    await assertFails(
      aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/presence/alice`).set({
        online: true,
        connectedAt: now,
        lastSeenAt: now,
        connectionState: 'ONLINE',
      }),
    );
    await assertFails(
      aliceRtdb.ref(`watch_party_rtdb/rooms/${roomId}/connectionStatus/alice`).set({
        state: 'ONLINE',
        updatedAt: now,
      }),
    );
  }
});

test('RTDB rejects far-future and stale timestamps while preserving Android ServerValue.TIMESTAMP and onDisconnect compatibility', async () => {
  await seedRoomRtdb('room_timestamps');

  const bobRtdb = rtdbFor(
    testEnv.authenticatedContext('bob', {
      firebase: { sign_in_provider: 'google.com' },
    }),
  );
  const now = Date.now();
  const SERVER_TIMESTAMP = { '.sv': 'timestamp' };

  // Reject far-future timestamps (+10 min, +1 day, arbitrary huge future)
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').set({
      online: true,
      connectedAt: now,
      lastSeenAt: now + 10 * 60 * 1000,
      connectionState: 'ONLINE',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').set({
      online: true,
      connectedAt: now + 24 * 60 * 60 * 1000,
      lastSeenAt: now,
      connectionState: 'ONLINE',
    }),
  );
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/connectionStatus/bob').set({
      state: 'ONLINE',
      updatedAt: 9_999_999_999_999,
    }),
  );
  // Reject ancient newly-written timestamps (-10 min)
  await assertFails(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').set({
      online: true,
      connectedAt: now,
      lastSeenAt: now - 10 * 60 * 1000,
      connectionState: 'ONLINE',
    }),
  );

  // Android connect write using ServerValue.TIMESTAMP ({ '.sv': 'timestamp' }) succeeds
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').set({
      online: true,
      connectedAt: SERVER_TIMESTAMP,
      lastSeenAt: SERVER_TIMESTAMP,
      connectionState: 'ONLINE',
    }),
  );
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/connectionStatus/bob').set({
      state: 'ONLINE',
      updatedAt: SERVER_TIMESTAMP,
    }),
  );

  // Simulate a 2-hour session: connectedAt is 2 hours old, then Android onDisconnect().updateChildren runs
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminRtdb = rtdbFor(ctx);
    await adminRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').set({
      online: true,
      connectedAt: now - 2 * 60 * 60 * 1000,
      lastSeenAt: now - 2 * 60 * 60 * 1000,
      connectionState: 'ONLINE',
    });
  });

  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/presence/bob').update({
      online: false,
      lastSeenAt: SERVER_TIMESTAMP,
      connectionState: 'OFFLINE',
    }),
  );
  await assertSucceeds(
    bobRtdb.ref('watch_party_rtdb/rooms/room_timestamps/connectionStatus/bob').set({
      state: 'OFFLINE',
      updatedAt: SERVER_TIMESTAMP,
    }),
  );
});

test('RTDB rejects authenticated users missing firebase.sign_in_provider claim fail-closed', async () => {
  await seedRoomRtdb('room_missing_provider');

  const noFirebaseRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: null,
    }),
  );
  const missingProviderRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: {},
    }),
  );
  const emptyProviderRtdb = rtdbFor(
    testEnv.authenticatedContext('alice', {
      firebase: { sign_in_provider: '' },
    }),
  );
  const now = Date.now();

  for (const db of [noFirebaseRtdb, missingProviderRtdb, emptyProviderRtdb]) {
    await assertFails(db.ref('watch_party_rtdb/rooms/room_missing_provider/playbackState').get());
    await assertFails(db.ref('watch_party_rtdb/rooms/room_missing_provider/presence').get());
    await assertFails(
      db.ref('watch_party_rtdb/rooms/room_missing_provider/presence/alice').set({
        online: true,
        connectedAt: now,
        lastSeenAt: now,
        connectionState: 'ONLINE',
      }),
    );
  }
});


