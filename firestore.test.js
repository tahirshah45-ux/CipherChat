const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";
const EVE_UID = "eve_uid_003";
const PAIR_ID = `${ALICE_UID}_${BOB_UID}`;
const ALICE_CODE = "CCH-A1B2-C3D4";
const BOB_CODE = "CCH-E5F6-G7H8";
const SAMPLE_PUB_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE9x8s3mN1aB4cD5eF6gH7iJ8kL9mN0pQ1rS2tU3vW4xY5zA6bC7dE8fG9hI0jK1lM2nO3pQ==";
const SAMPLE_FINGERPRINT = "A1B2C3D4E5F60718";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function pastDate(msAgo = 2000) {
  return new Date(Date.now() - msAgo);
}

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

test("Unauthenticated user: denied across all collections", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = pastDate();

  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(unauthDb.collection("key_directory").doc(ALICE_CODE).get());
  await assertFails(unauthDb.collection("conversations").where("participantUids", "array-contains", ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Alice",
      cipherCode: ALICE_CODE,
      publicKeyB64: SAMPLE_PUB_KEY,
      keyFingerprint: SAMPLE_FINGERPRINT,
      createdAt: now,
      updatedAt: now,
    })
  );
});

test("UserProfile: owner CRUD succeeds; cross-user & ghost fields fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Alice",
      cipherCode: ALICE_CODE,
      publicKeyB64: SAMPLE_PUB_KEY,
      keyFingerprint: SAMPLE_FINGERPRINT,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Partial update allowed
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      displayName: "Alice Vault",
      updatedAt: pastDate(1000),
    })
  );

  // Immutable createdAt cannot change
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      createdAt: pastDate(500),
      updatedAt: pastDate(500),
    })
  );

  // Shadow update with ghost field rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: pastDate(500),
    })
  );

  // Cross-user read & listing denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(aliceDb.collection("users").get());
});

test("KeyDirectory: exact get succeeds for signed-in partner; list & hijack fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(5000);

  await assertSucceeds(
    aliceDb.collection("key_directory").doc(ALICE_CODE).set({
      uid: ALICE_UID,
      cipherCode: ALICE_CODE,
      displayName: "Alice",
      publicKeyB64: SAMPLE_PUB_KEY,
      keyFingerprint: SAMPLE_FINGERPRINT,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Bob can resolve Alice's public key by exact Cipher Code
  await assertSucceeds(bobDb.collection("key_directory").doc(ALICE_CODE).get());

  // Listing key directory is forbidden (anti-scraping)
  await assertFails(bobDb.collection("key_directory").get());

  // Bob cannot overwrite Alice's key directory entry
  await assertFails(
    bobDb.collection("key_directory").doc(ALICE_CODE).update({
      publicKeyB64: SAMPLE_PUB_KEY,
      updatedAt: pastDate(1000),
    })
  );
});

test("Conversations & EncryptedMessages: participant E2EE flow, terminal read lock, & Eve isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  const created = pastDate(10000);

  // Orphaned message without parent conversation must fail
  await assertFails(
    aliceDb.collection("conversations").doc(PAIR_ID).collection("messages").doc("msg-orphan-1").set({
      pairId: PAIR_ID,
      senderUid: ALICE_UID,
      recipientUid: BOB_UID,
      participantUids: [ALICE_UID, BOB_UID],
      ciphertextB64: "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=",
      ivB64: "MTIzNDU2Nzg5MDEy",
      saltB64: "MTIzNDU2Nzg5MDEyMzQ1Ng==",
      keyVersion: 1,
      clientCreatedAtMs: Date.now() - 5000,
      status: "sent",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Create dedicated conversation
  await assertSucceeds(
    aliceDb.collection("conversations").doc(PAIR_ID).set({
      initiatorUid: ALICE_UID,
      initiatorName: "Alice",
      initiatorCipherCode: ALICE_CODE,
      initiatorPublicKeyB64: SAMPLE_PUB_KEY,
      partnerUid: BOB_UID,
      partnerName: "Bob",
      partnerCipherCode: BOB_CODE,
      partnerPublicKeyB64: SAMPLE_PUB_KEY,
      participantUids: [ALICE_UID, BOB_UID],
      messageCount: 0,
      lastMessageAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Filtered Kotlin query succeeds for Alice and Bob
  await assertSucceeds(
    aliceDb.collection("conversations").where("participantUids", "array-contains", ALICE_UID).get()
  );
  await assertSucceeds(
    bobDb.collection("conversations").where("participantUids", "array-contains", BOB_UID).get()
  );

  // Unfiltered list fails; Eve cannot read conversation
  await assertFails(aliceDb.collection("conversations").get());
  await assertFails(eveDb.collection("conversations").doc(PAIR_ID).get());

  // Send E2EE encrypted message (mirrors Kotlin repository payload; no @DocumentId `id` key)
  const msgRef = aliceDb.collection("conversations").doc(PAIR_ID).collection("messages").doc("550e8400-e29b-41d4-a716-446655440000");
  await assertSucceeds(
    msgRef.set({
      pairId: PAIR_ID,
      senderUid: ALICE_UID,
      recipientUid: BOB_UID,
      participantUids: [ALICE_UID, BOB_UID],
      ciphertextB64: "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=",
      ivB64: "MTIzNDU2Nzg5MDEy",
      saltB64: "MTIzNDU2Nzg5MDEyMzQ1Ng==",
      keyVersion: 1,
      clientCreatedAtMs: Date.now() - 5000,
      status: "sent",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Update conversation metadata (messageCount, lastMessageAt, updatedAt)
  await assertSucceeds(
    aliceDb.collection("conversations").doc(PAIR_ID).update({
      messageCount: 1,
      lastMessageAt: pastDate(1000),
      updatedAt: pastDate(1000),
    })
  );

  // Filtered messages query succeeds for Bob; unfiltered fails; Eve denied
  await assertSucceeds(
    bobDb.collection("conversations").doc(PAIR_ID).collection("messages")
      .where("participantUids", "array-contains", BOB_UID).get()
  );
  await assertFails(
    bobDb.collection("conversations").doc(PAIR_ID).collection("messages").get()
  );
  await assertFails(
    eveDb.collection("conversations").doc(PAIR_ID).collection("messages")
      .doc("550e8400-e29b-41d4-a716-446655440000").get()
  );

  // Bob marks message as read
  const bobMsgRef = bobDb.collection("conversations").doc(PAIR_ID).collection("messages")
    .doc("550e8400-e29b-41d4-a716-446655440000");
  await assertSucceeds(
    bobMsgRef.update({
      status: "read",
      updatedAt: pastDate(500),
    })
  );

  // Terminal state locking: once status is 'read', further status updates fail
  await assertFails(
    bobMsgRef.update({
      status: "delivered",
      updatedAt: pastDate(200),
    })
  );

  // Ciphertext tampering fails
  await assertFails(
    aliceDb.collection("conversations").doc(PAIR_ID).collection("messages")
      .doc("550e8400-e29b-41d4-a716-446655440000")
      .update({
        ciphertextB64: "dGFtcGVyZWQ=",
        updatedAt: pastDate(200),
      })
  );

  // Future timestamp tampering fails
  await assertFails(
    aliceDb.collection("conversations").doc(PAIR_ID).collection("messages")
      .doc("msg-future-1").set({
        pairId: PAIR_ID,
        senderUid: ALICE_UID,
        recipientUid: BOB_UID,
        participantUids: [ALICE_UID, BOB_UID],
        ciphertextB64: "YWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo=",
        ivB64: "MTIzNDU2Nzg5MDEy",
        saltB64: "MTIzNDU2Nzg5MDEyMzQ1Ng==",
        keyVersion: 1,
        clientCreatedAtMs: Date.now(),
        status: "sent",
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
  );
});
