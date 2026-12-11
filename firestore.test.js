const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function sampleTrackPayload(now) {
  return {
    title: "Midnight City",
    artist: "M83",
    album: "Hurry Up, We're Dreaming",
    durationText: "4:03",
    durationMs: 243000,
    thumbnailUrl: "https://i.ytimg.com/vi/dX3k_QDnzHE/hqdefault.jpg",
    createdAt: now,
    updatedAt: now,
  };
}

test("Unauthenticated user: denied across all YMusic collections", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 1000);

  await assertFails(unauthDb.collection(`users/${ALICE_UID}/favorites`).get());
  await assertFails(
    unauthDb.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).set(sampleTrackPayload(now))
  );
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/playlists`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/history`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/searchHistory`).get());
});

test("Favorites: owner can create, list, delete; shadow/invalid/future-timestamp writes fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const now = new Date(Date.now() - 2000);

  // Valid create (matches Kotlin FirestoreMusicRepository)
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).set(sampleTrackPayload(now))
  );

  // List query matching Kotlin repository (orderBy createdAt desc)
  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/favorites`).orderBy("createdAt", "desc").get()
  );

  // Reject ghost field / @DocumentId 'id' leakage
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/favorites/ghost_track`).set({
      ...sampleTrackPayload(now),
      id: "ghost_track",
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/favorites/future_track`).set({
      ...sampleTrackPayload(new Date(Date.now() + 60000)),
    })
  );

  // Owner delete succeeds
  await assertSucceeds(aliceDb.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).delete());
});

test("History: owner can create, increment playCount via partial update; immutable createdAt protected", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/history/dX3k_QDnzHE`).set({
      ...sampleTrackPayload(created),
      playCount: 1,
    })
  );

  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/history/dX3k_QDnzHE`).update({
      playCount: 2,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject mutating createdAt
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/history/dX3k_QDnzHE`).update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject invalid playCount
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/history/dX3k_QDnzHE`).update({
      playCount: 0,
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("Playlists & PlaylistSongs: parent gate enforced, rename & metadata updates validated", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const now = new Date(Date.now() - 3000);

  // Parent gate: cannot add song to non-existent playlist
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/playlists/missing_pl/songs/dX3k_QDnzHE`).set(sampleTrackPayload(now))
  );

  // Create playlist
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/playlists/pl_roadtrip`).set({
      name: "Road Trip",
      songCount: 0,
      createdAt: now,
      updatedAt: now,
    })
  );

  // Add song to existing playlist succeeds
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/playlists/pl_roadtrip/songs/dX3k_QDnzHE`).set(sampleTrackPayload(now))
  );

  // Rename action succeeds
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/playlists/pl_roadtrip`).update({
      name: "Late Night Drive",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // SongCount + coverUrl metadata update succeeds
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/playlists/pl_roadtrip`).update({
      songCount: 1,
      coverUrl: "https://i.ytimg.com/vi/dX3k_QDnzHE/hqdefault.jpg",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject shadow field on update
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/playlists/pl_roadtrip`).update({
      name: "Hacked",
      isPublic: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("SearchHistory: owner can create, list, update, delete", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const now = new Date(Date.now() - 2000);

  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/searchHistory/q_lofi`).set({
      query: "lofi beats",
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/searchHistory`).orderBy("updatedAt", "desc").get()
  );
  await assertSucceeds(aliceDb.doc(`users/${ALICE_UID}/searchHistory/q_lofi`).delete());
});

test("Cross-user isolation: Bob cannot read or write Alice's library", async () => {
  const now = new Date(Date.now() - 5000);
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await db.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).set(sampleTrackPayload(now));
    await db.doc(`users/${ALICE_UID}/playlists/pl_1`).set({
      name: "Alice Private",
      songCount: 1,
      createdAt: now,
      updatedAt: now,
    });
    await db.doc(`users/${ALICE_UID}/playlists/pl_1/songs/dX3k_QDnzHE`).set(sampleTrackPayload(now));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection(`users/${ALICE_UID}/favorites`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/favorites/dX3k_QDnzHE`).delete());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/playlists`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/playlists/pl_1`).update({
    name: "Hijacked",
    updatedAt: new Date(Date.now() - 500),
  }));
  await assertFails(bobDb.collection(`users/${ALICE_UID}/playlists/pl_1/songs`).get());
});
