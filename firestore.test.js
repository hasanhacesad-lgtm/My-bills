const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const NAMED_DATABASE_ID = "ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d";
const ALICE_UID = "alice_user_123";
const BOB_UID = "bob_user_456";

const rawEmulatorHost = process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085";
const [emulatorHost, emulatorPortStr] = rawEmulatorHost.split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

// Fail-closed local emulator isolation guard
if (PROJECT_ID !== "demo-no-project") {
  throw new Error(`Refusing to run rules tests against non-demo project: ${PROJECT_ID}`);
}
if (emulatorHost !== "127.0.0.1" && emulatorHost !== "localhost") {
  throw new Error(`Refusing to connect to non-localhost emulator host: ${emulatorHost}`);
}
if (!Number.isInteger(emulatorPort) || emulatorPort <= 0) {
  throw new Error(`Invalid FIRESTORE_EMULATOR_HOST port: ${rawEmulatorHost}`);
}

const ALL_SIX_CATEGORIES = [
  "GROCERIES",
  "CLEANING",
  "TRANSPORT",
  "SERVICES",
  "CLOTHING_SHOES",
  "OTHER",
];

function makeValidModernRow(index) {
  const qty = (index % 3) + 1;
  const unitPrice = 10.5 + index;
  return {
    name: `منتج ${index + 1}`,
    price: Number((qty * unitPrice).toFixed(2)),
    category: ALL_SIX_CATEGORIES[index % ALL_SIX_CATEGORIES.length],
    quantity: qty,
    unitPrice,
  };
}

function makeValidModernRows(count) {
  return Array.from({ length: count }, (_, idx) => makeValidModernRow(idx));
}

function makeEmulatorAuthToken(uid) {
  const header = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const nowSec = Math.floor(Date.now() / 1000);
  const payload = Buffer.from(
    JSON.stringify({
      iss: `https://securetoken.google.com/${PROJECT_ID}`,
      aud: PROJECT_ID,
      auth_time: nowSec - 60,
      user_id: uid,
      sub: uid,
      iat: nowSec - 60,
      exp: nowSec + 3600,
      firebase: { sign_in_provider: "google.com" },
    })
  ).toString("base64url");
  return `${header}.${payload}.`;
}

function toFirestoreValue(val) {
  if (val === null) return { nullValue: null };
  if (val instanceof Date) return { timestampValue: val.toISOString() };
  if (typeof val === "boolean") return { booleanValue: val };
  if (typeof val === "number") {
    return Number.isInteger(val) ? { integerValue: String(val) } : { doubleValue: val };
  }
  if (typeof val === "string") return { stringValue: val };
  if (Array.isArray(val)) {
    return { arrayValue: { values: val.map(toFirestoreValue) } };
  }
  if (typeof val === "object") {
    const fields = {};
    for (const [k, v] of Object.entries(val)) {
      if (v !== undefined) fields[k] = toFirestoreValue(v);
    }
    return { mapValue: { fields } };
  }
  throw new Error(`Unsupported Firestore REST value type: ${typeof val}`);
}

function toFirestoreDocument(obj) {
  const fields = {};
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined) fields[k] = toFirestoreValue(v);
  }
  return { fields };
}

before(async () => {
  // Fail closed if local Firestore emulator is unreachable
  const healthResp = await fetch(`http://${emulatorHost}:${emulatorPort}/`).catch((err) => {
    throw new Error(`Local Firestore emulator unreachable at ${emulatorHost}:${emulatorPort}: ${err.message}`);
  });
  if (!healthResp.ok && healthResp.status >= 500) {
    throw new Error(`Local Firestore emulator unhealthy: HTTP ${healthResp.status}`);
  }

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

function validProfilePayload(uid, ts) {
  return {
    userId: uid,
    selectedPeriod: "MONTHLY",
    seededDefaults: true,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validInvoicePayload(uid, ts) {
  return {
    userId: uid,
    title: "خبز، صابون، قهوة",
    amount: 100.0,
    categories: ["GROCERIES", "CLEANING"],
    hasReceiptPhoto: false,
    invoiceDateMs: Date.now() - 3600000,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validIncomePayload(uid, ts) {
  return {
    userId: uid,
    amount: 10000.0,
    periodType: "MONTHLY",
    cycleLabel: "ديسمبر",
    cycleStartLabel: "١ ديسمبر",
    source: "راتب شهري",
    recordedAtMs: Date.now() - 3600000,
    createdAt: ts,
    updatedAt: ts,
  };
}

test("Unauthenticated users cannot read or write any collection", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const ts = new Date(Date.now() - 2000);

  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set(validProfilePayload(ALICE_UID, ts))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("invoices").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_1")
      .set(validInvoicePayload(ALICE_UID, ts))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("incomes").get()
  );
});

test("User profile: owner create, partial update, and denial of ghost fields or cross-user access", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set(validProfilePayload(ALICE_UID, created))
  );

  // Listing /users is always denied
  await assertFails(aliceDb.collection("users").get());

  // Partial update of selectedPeriod succeeds
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      selectedPeriod: "WEEKLY",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject ghost field shadow update
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      selectedPeriod: "MONTHLY",
      isAdmin: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Cross-user read/write denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      selectedPeriod: "WEEKLY",
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

test("Invoices: owner CRUD, Kotlin-mirrored queries, optional fields, and security bounds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);

  // Create invoice without optional fields
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_1")
      .set(validInvoicePayload(ALICE_UID, created))
  );

  // Create invoice with optional notes, receiptPhotoUri, and lineItems
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_2")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        title: "بطاقة مترو، تاكسي",
        amount: 85.0,
        categories: ["TRANSPORT"],
        hasReceiptPhoto: true,
        receiptPhotoUri: "content://media/picker/0/1234",
        notes: "مشوار وسط المدينة",
        lineItems: [
          { name: "بطاقة مترو", price: 35.0, category: "TRANSPORT" },
          { name: "تاكسي", price: 50.0, category: "TRANSPORT" },
        ],
      })
  );

  // List subcollection (mirrors Kotlin repository query)
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .orderBy("invoiceDateMs", "desc")
      .get()
  );

  // Partial update succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_1")
      .update({
        title: "خبز، صابون، قهوة، حليب",
        amount: 125.5,
        updatedAt: new Date(Date.now() - 1000),
      })
  );

  // Reject @DocumentId 'id' inside document body
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_bad_id")
      .set({
        id: "inv_bad_id",
        ...validInvoicePayload(ALICE_UID, created),
      })
  );

  // Reject negative/zero amount and tampered future timestamp
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_neg")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        amount: 0,
      })
  );

  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_future")
      .set(validInvoicePayload(ALICE_UID, new Date(Date.now() + 60000)))
  );

  // Reject identity spoofing (writing Bob's userId into Alice's subcollection)
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_spoof")
      .set(validInvoicePayload(BOB_UID, created))
  );

  // Cross-user read/list/update/delete denied
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("invoices").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("invoices").doc("inv_1").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_1")
      .delete()
  );

  // Owner delete succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_1")
      .delete()
  );
});

test("Invoices: 6 categories allowed, 7 denied, 31 rows denied, currency validation, and cross-user denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);

  const allSixCategories = [...ALL_SIX_CATEGORIES];

  // 6 valid categories (including CLOTHING_SHOES) + quantity/unitPrice + TRY currency succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_6_cats")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: allSixCategories,
        currencyCode: "TRY",
        lineItems: [
          {
            name: "معطف شتوي",
            price: 600.0,
            category: "CLOTHING_SHOES",
            quantity: 2,
            unitPrice: 300.0,
          },
        ],
      })
  );

  // 7 categories denied
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_7_cats")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: [...allSixCategories, "GROCERIES"],
      })
  );

  // Unknown category denied
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_unknown_cat")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: ["HEALTHCARE"],
      })
  );

  // 30 lineItems allowed, 31 lineItems denied
  const thirtyRows = Array.from({ length: 30 }, (_, idx) => ({
    name: `منتج ${idx + 1}`,
    price: 10.0,
    category: "GROCERIES",
    quantity: 1,
    unitPrice: 10.0,
  }));
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_30_rows")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        amount: 300.0,
        categories: ["GROCERIES"],
        lineItems: thirtyRows,
      })
  );

  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_31_rows")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        amount: 310.0,
        categories: ["GROCERIES"],
        lineItems: [
          ...thirtyRows,
          { name: "منتج 31", price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: 10.0 },
        ],
      })
  );

  // USD & EUR without customCurrencyLabel succeed
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_usd")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "USD",
      })
  );

  // CUSTOM with valid bounded customCurrencyLabel succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_custom_ok")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "CUSTOM",
        customCurrencyLabel: "د.أ",
      })
  );

  // CUSTOM missing or blank or >10 char label denied
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_custom_missing")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "CUSTOM",
      })
  );
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_custom_long")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "CUSTOM",
        customCurrencyLabel: "12345678901",
      })
  );

  // Standard currency with customCurrencyLabel denied
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_usd_with_custom")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "USD",
        customCurrencyLabel: "USDX",
      })
  );

  // Unknown currencyCode denied
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_bad_currency")
      .set({
        ...validInvoicePayload(ALICE_UID, created),
        currencyCode: "GBP",
      })
  );

  // Cross-user create and update denied
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_bob_attempt")
      .set(validInvoicePayload(ALICE_UID, created))
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc("inv_6_cats")
      .update({ amount: 999.0, updatedAt: new Date(Date.now() - 500) })
  );
});

test("Incomes: owner CRUD, list query, periodType validation, and cross-user isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);

  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("incomes")
      .doc("inc_1")
      .set(validIncomePayload(ALICE_UID, created))
  );

  // Mirrors Kotlin repository query
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("incomes")
      .orderBy("recordedAtMs", "asc")
      .get()
  );

  // Reject invalid periodType
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("incomes")
      .doc("inc_bad_period")
      .set({
        ...validIncomePayload(ALICE_UID, created),
        periodType: "YEARLY",
      })
  );

  // Partial update succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("incomes")
      .doc("inc_1")
      .update({
        amount: 10500.0,
        updatedAt: new Date(Date.now() - 1000),
      })
  );

  // Cross-user access denied
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("incomes").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("incomes")
      .doc("inc_1")
      .delete()
  );
});

// ============================================================================
// H2 REGRESSION & BOUNDED PER-ROW LINE ITEM VALIDATION SUITES
// ============================================================================

test("H2 Valid payloads: missing, null, 0, 1 legacy, 2, and 30 modern rows succeed on create & update; 31 denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const invoicesCol = aliceDb.collection("users").doc(ALICE_UID).collection("invoices");
  const created = new Date(Date.now() - 10000);
  const updated = new Date(Date.now() - 2000);

  // 1. Missing lineItems (create + update)
  await assertSucceeds(invoicesCol.doc("h2_missing").set(validInvoicePayload(ALICE_UID, created)));
  await assertSucceeds(
    invoicesCol.doc("h2_missing").update({ amount: 110.0, updatedAt: updated })
  );

  // 2. Explicit null lineItems (create + update)
  await assertSucceeds(
    invoicesCol.doc("h2_null").set({
      ...validInvoicePayload(ALICE_UID, created),
      lineItems: null,
    })
  );
  await assertSucceeds(
    invoicesCol.doc("h2_null").update({ lineItems: null, updatedAt: updated })
  );

  // 3. Empty list [] lineItems (create + update)
  await assertSucceeds(
    invoicesCol.doc("h2_empty").set({
      ...validInvoicePayload(ALICE_UID, created),
      lineItems: [],
    })
  );
  await assertSucceeds(
    invoicesCol.doc("h2_empty").update({ lineItems: [], updatedAt: updated })
  );
  const emptySnap = await assertSucceeds(invoicesCol.doc("h2_empty").get());
  assert.deepEqual(emptySnap.data().lineItems, []);

  // 4. Single legacy row omitting optional quantity & unitPrice + explicit null unitPrice control
  const legacyRow = { name: "خبز بلدي", price: 25.0, category: "GROCERIES" };
  await assertSucceeds(
    invoicesCol.doc("h2_legacy_1").set({
      ...validInvoicePayload(ALICE_UID, created),
      amount: 25.0,
      categories: ["GROCERIES"],
      lineItems: [legacyRow],
    })
  );
  const legacyNullUnitRow = { name: "حليب", price: 40.0, category: "GROCERIES", unitPrice: null };
  await assertSucceeds(
    invoicesCol.doc("h2_legacy_1").update({
      amount: 40.0,
      lineItems: [legacyNullUnitRow],
      updatedAt: updated,
    })
  );
  const legacySnap = await assertSucceeds(invoicesCol.doc("h2_legacy_1").get());
  assert.equal(legacySnap.data().lineItems.length, 1);
  assert.equal(legacySnap.data().lineItems[0].name, "حليب");
  assert.equal(legacySnap.data().lineItems[0].unitPrice, null);

  // 5. Two modern rows (create + update + read-back)
  const twoRows = makeValidModernRows(2);
  await assertSucceeds(
    invoicesCol.doc("h2_two_rows").set({
      ...validInvoicePayload(ALICE_UID, created),
      categories: ["GROCERIES", "CLEANING"],
      currencyCode: "EUR",
      lineItems: twoRows,
    })
  );
  const twoRowsUpdated = [makeValidModernRow(4), makeValidModernRow(5)];
  await assertSucceeds(
    invoicesCol.doc("h2_two_rows").update({
      categories: ["CLOTHING_SHOES", "OTHER"],
      lineItems: twoRowsUpdated,
      updatedAt: updated,
    })
  );
  const twoSnap = await assertSucceeds(invoicesCol.doc("h2_two_rows").get());
  assert.equal(twoSnap.data().lineItems.length, 2);
  assert.equal(twoSnap.data().lineItems[1].category, "OTHER");

  // 6. Full 30 modern rows with all 6 categories & CUSTOM currency on BOTH create and update
  const thirtyRowsCreate = makeValidModernRows(30);
  await assertSucceeds(
    invoicesCol.doc("h2_thirty_modern").set({
      ...validInvoicePayload(ALICE_UID, created),
      amount: 1500.0,
      categories: ALL_SIX_CATEGORIES,
      currencyCode: "CUSTOM",
      customCurrencyLabel: "SAR",
      lineItems: thirtyRowsCreate,
    })
  );
  const snap30Create = await assertSucceeds(invoicesCol.doc("h2_thirty_modern").get());
  assert.equal(snap30Create.data().lineItems.length, 30);
  assert.equal(snap30Create.data().lineItems[0].name, "منتج 1");
  assert.equal(snap30Create.data().lineItems[29].name, "منتج 30");
  assert.equal(snap30Create.data().lineItems[29].category, "OTHER");
  assert.equal(snap30Create.data().currencyCode, "CUSTOM");
  assert.equal(snap30Create.data().customCurrencyLabel, "SAR");

  const thirtyRowsUpdate = makeValidModernRows(30).map((r, i) => ({
    ...r,
    name: `تحديث ${i + 1}`,
  }));
  await assertSucceeds(
    invoicesCol.doc("h2_thirty_modern").update({
      amount: 1600.0,
      lineItems: thirtyRowsUpdate,
      updatedAt: updated,
    })
  );
  const snap30Update = await assertSucceeds(invoicesCol.doc("h2_thirty_modern").get());
  assert.equal(snap30Update.data().lineItems.length, 30);
  assert.equal(snap30Update.data().lineItems[29].name, "تحديث 30");

  // 7. 31 rows denied on BOTH create and update
  const thirtyOneRows = makeValidModernRows(31);
  await assertFails(
    invoicesCol.doc("h2_thirty_one_create").set({
      ...validInvoicePayload(ALICE_UID, created),
      categories: ALL_SIX_CATEGORIES,
      lineItems: thirtyOneRows,
    })
  );
  await assertFails(
    invoicesCol.doc("h2_thirty_modern").update({
      lineItems: thirtyOneRows,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("H2 Per-index coverage: every index 0..29 independently rejects malformed row on create & update", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const invoicesCol = aliceDb.collection("users").doc(ALICE_UID).collection("invoices");
  const created = new Date(Date.now() - 15000);
  const baseRows = makeValidModernRows(30);

  // Positive companion control: valid 30-row doc succeeds on create & update
  await assertSucceeds(
    invoicesCol.doc("h2_idx_control").set({
      ...validInvoicePayload(ALICE_UID, created),
      categories: ALL_SIX_CATEGORIES,
      currencyCode: "TRY",
      lineItems: baseRows,
    })
  );
  await assertSucceeds(
    invoicesCol.doc("h2_idx_control").update({
      lineItems: baseRows,
      updatedAt: new Date(Date.now() - 5000),
    })
  );

  const malformedSentinel = {
    name: "بند فاسد",
    price: 15.0,
    category: "INVALID_CATEGORY",
    quantity: 1,
    unitPrice: 15.0,
  };

  // Every single index 0..29 must be rejected independently on both CREATE and UPDATE
  for (let idx = 0; idx < 30; idx++) {
    const poisonedRows = baseRows.map((row, i) => (i === idx ? malformedSentinel : row));

    await assertFails(
      invoicesCol.doc(`h2_bad_create_idx_${idx}`).set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: ALL_SIX_CATEGORIES,
        lineItems: poisonedRows,
      })
    );

    await assertFails(
      invoicesCol.doc("h2_idx_control").update({
        lineItems: poisonedRows,
        updatedAt: new Date(Date.now() - 2000),
      })
    );
  }
});

test("H2 Field-specific constraints: malformed non-map, missing keys, name, price, category, quantity, and unitPrice denied at late index", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const invoicesCol = aliceDb.collection("users").doc(ALICE_UID).collection("invoices");
  const created = new Date(Date.now() - 15000);
  const base30 = makeValidModernRows(30);

  // Seed valid target invoice for update checks
  await assertSucceeds(
    invoicesCol.doc("h2_field_target").set({
      ...validInvoicePayload(ALICE_UID, created),
      categories: ALL_SIX_CATEGORIES,
      lineItems: base30,
    })
  );

  // Positive controls at late index 29: optional fields omitted & unitPrice explicitly null
  const lateOptionalAbsent = base30.map((r, i) =>
    i === 29 ? { name: "سطر قديم متأخر", price: 42.5, category: "SERVICES" } : r
  );
  await assertSucceeds(
    invoicesCol.doc("h2_late_opt_absent").set({
      ...validInvoicePayload(ALICE_UID, created),
      categories: ALL_SIX_CATEGORIES,
      lineItems: lateOptionalAbsent,
    })
  );
  const lateUnitPriceNull = base30.map((r, i) =>
    i === 29
      ? { name: "سطر بوحدة فارغة", price: 42.5, category: "CLOTHING_SHOES", quantity: 2, unitPrice: null }
      : r
  );
  await assertSucceeds(
    invoicesCol.doc("h2_field_target").update({
      lineItems: lateUnitPriceNull,
      updatedAt: new Date(Date.now() - 4000),
    })
  );

  const malformedCases = [
    ["non_map_string", "not-a-map"],
    ["non_map_number", 12345],
    ["non_map_null", null],
    ["non_map_list", ["nested"]],
    ["missing_name", { price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: 10.0 }],
    ["missing_price", { name: "خبز", category: "GROCERIES", quantity: 1, unitPrice: 10.0 }],
    ["missing_category", { name: "خبز", price: 10.0, quantity: 1, unitPrice: 10.0 }],
    ["name_empty", { name: "", price: 10.0, category: "GROCERIES" }],
    ["name_overlong_81", { name: "أ".repeat(81), price: 10.0, category: "GROCERIES" }],
    ["name_wrong_type_num", { name: 999, price: 10.0, category: "GROCERIES" }],
    ["name_wrong_type_null", { name: null, price: 10.0, category: "GROCERIES" }],
    ["price_zero", { name: "خبز", price: 0, category: "GROCERIES" }],
    ["price_negative", { name: "خبز", price: -5.5, category: "GROCERIES" }],
    ["price_over_max", { name: "خبز", price: 100000001, category: "GROCERIES" }],
    ["price_wrong_type_str", { name: "خبز", price: "10.0", category: "GROCERIES" }],
    ["price_wrong_type_null", { name: "خبز", price: null, category: "GROCERIES" }],
    ["category_unknown", { name: "دواء", price: 10.0, category: "HEALTHCARE" }],
    ["category_wrong_type_num", { name: "خبز", price: 10.0, category: 1 }],
    ["category_wrong_type_null", { name: "خبز", price: 10.0, category: null }],
    ["quantity_zero", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 0 }],
    ["quantity_negative", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: -2 }],
    ["quantity_fractional", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1.5 }],
    ["quantity_over_max", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1000000 }],
    ["quantity_null", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: null }],
    ["quantity_wrong_type_str", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: "2" }],
    ["unitPrice_zero", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: 0 }],
    ["unitPrice_negative", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: -1.25 }],
    ["unitPrice_over_max", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: 100000001 }],
    ["unitPrice_wrong_type_str", { name: "خبز", price: 10.0, category: "GROCERIES", quantity: 1, unitPrice: "10" }],
  ];

  // Test every field constraint at late index 29 (in a 30-row list) AND index 1 (in a 2-row list)
  for (const [label, badEntry] of malformedCases) {
    const poisoned30 = base30.map((r, i) => (i === 29 ? badEntry : r));
    await assertFails(
      invoicesCol.doc(`h2_f30_${label}`).set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: ALL_SIX_CATEGORIES,
        lineItems: poisoned30,
      })
    );
    await assertFails(
      invoicesCol.doc("h2_field_target").update({
        lineItems: poisoned30,
        updatedAt: new Date(Date.now() - 1000),
      })
    );

    const poisoned2 = [makeValidModernRow(0), badEntry];
    await assertFails(
      invoicesCol.doc(`h2_f2_${label}`).set({
        ...validInvoicePayload(ALICE_UID, created),
        categories: ["GROCERIES"],
        lineItems: poisoned2,
      })
    );
  }
});

test("H2 Atomicity & isolation: denied create leaves no doc, denied update leaves all fields unchanged, cross-user/unauth denied", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const invoicesCol = aliceDb.collection("users").doc(ALICE_UID).collection("invoices");
  const created = new Date(Date.now() - 20000);

  // 1. Denied create with malformed index 1 leaves NO document
  const deniedCreateId = "h2_atomic_create_denied";
  await assertFails(
    invoicesCol.doc(deniedCreateId).set({
      ...validInvoicePayload(ALICE_UID, created),
      lineItems: [
        makeValidModernRow(0),
        { name: "فاسد", price: -10, category: "GROCERIES" },
      ],
    })
  );
  const absentSnap = await assertSucceeds(invoicesCol.doc(deniedCreateId).get());
  assert.equal(absentSnap.exists, false);

  // 2. Denied update with malformed index 29 leaves ALL fields (including timestamps & list) unchanged
  const targetId = "h2_atomic_update_target";
  const initialRows = makeValidModernRows(30);
  const initialPayload = {
    ...validInvoicePayload(ALICE_UID, created),
    title: "فاتورة أصلية ثابتة",
    amount: 750.0,
    categories: ALL_SIX_CATEGORIES,
    currencyCode: "TRY",
    lineItems: initialRows,
  };
  await assertSucceeds(invoicesCol.doc(targetId).set(initialPayload));
  const beforeSnap = await assertSucceeds(invoicesCol.doc(targetId).get());
  const beforeData = beforeSnap.data();

  const badUpdateRows = initialRows.map((r, i) =>
    i === 29 ? { name: "تعديل فاسد", price: 10.0, category: "UNKNOWN_CAT" } : r
  );
  await assertFails(
    invoicesCol.doc(targetId).update({
      title: "عنوان يجب ألا يُحفظ",
      amount: 999.0,
      lineItems: badUpdateRows,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  const afterSnap = await assertSucceeds(invoicesCol.doc(targetId).get());
  assert.equal(afterSnap.exists, true);
  const afterData = afterSnap.data();
  assert.equal(afterData.title, beforeData.title);
  assert.equal(afterData.amount, beforeData.amount);
  assert.deepEqual(afterData.categories, beforeData.categories);
  assert.equal(afterData.currencyCode, beforeData.currencyCode);
  assert.equal(afterData.createdAt.toMillis(), beforeData.createdAt.toMillis());
  assert.equal(afterData.updatedAt.toMillis(), beforeData.updatedAt.toMillis());
  assert.deepEqual(afterData.lineItems, beforeData.lineItems);

  // 3. Cross-user and unauthenticated denial preserved on multi-row invoice
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("invoices").doc(targetId).get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("invoices")
      .doc(targetId)
      .update({ amount: 1.0, updatedAt: new Date(Date.now() - 500) })
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("invoices").doc(targetId).get()
  );
});

test("H2 Named database (ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d): explicit rules loaded, valid 30-row succeeds, late-row and cross-user denied", async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  const baseUrl = `http://${emulatorHost}:${emulatorPort}`;
  const dbPath = `/v1/projects/${PROJECT_ID}/databases/${NAMED_DATABASE_ID}/documents`;
  const aliceToken = makeEmulatorAuthToken(ALICE_UID);
  const bobToken = makeEmulatorAuthToken(BOB_UID);

  // Explicitly load edited firestore.rules onto the configured named database
  const loadResp = await fetch(
    `${baseUrl}/emulator/v1/projects/${PROJECT_ID}/databases/${NAMED_DATABASE_ID}:securityRules`,
    {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ rules: { files: [{ name: "firestore.rules", content: rules }] } }),
    }
  );
  assert.equal(loadResp.status, 200, "Failed to explicitly load firestore.rules onto named database");

  // Clear named database documents
  const clearResp = await fetch(
    `${baseUrl}/emulator/v1/projects/${PROJECT_ID}/databases/${NAMED_DATABASE_ID}/documents`,
    { method: "DELETE" }
  );
  assert.equal(clearResp.status, 200);

  // 1. Unauthenticated GET must fail with 403 PERMISSION_DENIED (proves rules are active, not open)
  const unauthGet = await fetch(`${baseUrl}${dbPath}/users/${ALICE_UID}/invoices/named_valid_30`);
  assert.equal(unauthGet.status, 403);

  const created = new Date(Date.now() - 10000);
  const valid30 = makeValidModernRows(30);
  const validDoc = toFirestoreDocument({
    ...validInvoicePayload(ALICE_UID, created),
    categories: ALL_SIX_CATEGORIES,
    currencyCode: "TRY",
    lineItems: valid30,
  });

  // 2. Owner valid 30-row create succeeds (HTTP 200)
  const createOk = await fetch(
    `${baseUrl}${dbPath}/users/${ALICE_UID}/invoices?documentId=named_valid_30`,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${aliceToken}`,
      },
      body: JSON.stringify(validDoc),
    }
  );
  assert.equal(createOk.status, 200, `Named DB valid 30-row create failed: ${await createOk.clone().text()}`);

  // Read back and verify 30 rows persisted
  const readOk = await fetch(`${baseUrl}${dbPath}/users/${ALICE_UID}/invoices/named_valid_30`, {
    headers: { Authorization: `Bearer ${aliceToken}` },
  });
  assert.equal(readOk.status, 200);
  const readJson = await readOk.json();
  assert.equal(readJson.fields.lineItems.arrayValue.values.length, 30);

  // 3. Malformed late row (index 29) create denied (HTTP 403)
  const bad30 = valid30.map((r, i) =>
    i === 29 ? { name: "فاسد", price: 10.0, category: "BAD_CAT", quantity: 1, unitPrice: 10.0 } : r
  );
  const createBad = await fetch(
    `${baseUrl}${dbPath}/users/${ALICE_UID}/invoices?documentId=named_bad_29`,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${aliceToken}`,
      },
      body: JSON.stringify(
        toFirestoreDocument({
          ...validInvoicePayload(ALICE_UID, created),
          categories: ALL_SIX_CATEGORIES,
          lineItems: bad30,
        })
      ),
    }
  );
  assert.equal(createBad.status, 403);

  // 4. Malformed late row (index 29) update denied (HTTP 403)
  const patchBad = await fetch(
    `${baseUrl}${dbPath}/users/${ALICE_UID}/invoices/named_valid_30?updateMask.fieldPaths=lineItems&updateMask.fieldPaths=updatedAt`,
    {
      method: "PATCH",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${aliceToken}`,
      },
      body: JSON.stringify(
        toFirestoreDocument({
          lineItems: bad30,
          updatedAt: new Date(Date.now() - 1000),
        })
      ),
    }
  );
  assert.equal(patchBad.status, 403);

  // 5. Cross-user (Bob) read & write denied (HTTP 403)
  const bobGet = await fetch(`${baseUrl}${dbPath}/users/${ALICE_UID}/invoices/named_valid_30`, {
    headers: { Authorization: `Bearer ${bobToken}` },
  });
  assert.equal(bobGet.status, 403);

  const bobWrite = await fetch(
    `${baseUrl}${dbPath}/users/${ALICE_UID}/invoices?documentId=named_bob_spoof`,
    {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${bobToken}`,
      },
      body: JSON.stringify(validDoc),
    }
  );
  assert.equal(bobWrite.status, 403);
});
