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

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

test("Unauthenticated user cannot read or write any user data", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 1000);

  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("persons").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("folders").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("transactions").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("persons").doc("p1").set({
      userId: ALICE_UID,
      name: "Alice",
      createdAt: now,
      updatedAt: now,
    })
  );
});

test("User profile: owner can create and update preferences; cross-user denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      email: "alice@gmail.com",
      displayName: "Alice",
      sources: ["Banque", "Client"],
      autoSync: true,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      sources: ["Banque", "Client", "Mission"],
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(aliceDb.collection("users").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      displayName: "Hacked",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("Persons: owner CRUD succeeds; extra id field, future timestamp, and cross-user fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_1").set({
      userId: ALICE_UID,
      name: "Riahi",
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").get()
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_1").update({
      name: "Riahi M.",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_2").set({
      id: "p_2",
      userId: ALICE_UID,
      name: "Bad Id",
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_3").set({
      userId: ALICE_UID,
      name: "Future",
      createdAt: new Date(Date.now() + 60000),
      updatedAt: now,
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_1").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("persons").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_1").delete());

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("persons").doc("p_1").delete()
  );
});

test("Folders: owner CRUD & settle update succeed; ghost field and cross-user fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("folders").doc("f_1").set({
      userId: ALICE_UID,
      name: "Riahi - Dépenses du 01/12/2026 au 22/12/2026",
      personId: "p_1",
      startDateMillis: 1700000000000,
      endDateMillis: 1700100000000,
      settled: false,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("folders").doc("f_backup").set({
      userId: ALICE_UID,
      name: "Backup 2026-12-22",
      personId: "",
      startDateMillis: 1700000000000,
      endDateMillis: 1700100000000,
      settled: false,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("folders").doc("f_1").update({
      settled: true,
      endDateMillis: 1700200000000,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("folders").doc("f_1").update({
      ghostField: true,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("folders").get());
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("folders").doc("f_1").delete());
});

test("Transactions: owner CRUD & folder query succeed; invalid enum, negative amount, cross-user fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_1").set({
      userId: ALICE_UID,
      folderId: "f_1",
      type: "CASH_OUT",
      amount: 1250.5,
      currency: "DZD",
      source: "",
      missionObject: "Carburant mission",
      dateMillis: 1700050000000,
      photoUris: "",
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").where("folderId", "==", "f_1").get()
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_1").update({
      amount: 1500,
      missionObject: "Carburant A/R",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_bad_amount").set({
      userId: ALICE_UID,
      folderId: "f_1",
      type: "CASH_OUT",
      amount: -50,
      currency: "DZD",
      source: "",
      missionObject: "Negative",
      dateMillis: 1700050000000,
      photoUris: "",
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_bad_type").set({
      userId: ALICE_UID,
      folderId: "f_1",
      type: "TRANSFER",
      amount: 100,
      currency: "DZD",
      source: "",
      missionObject: "Invalid type",
      dateMillis: 1700050000000,
      photoUris: "",
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("transactions").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_1").delete());

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("transactions").doc("t_1").delete()
  );
});
