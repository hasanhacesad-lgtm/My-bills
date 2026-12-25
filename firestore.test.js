const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_user_123";
const BOB_UID = "bob_user_456";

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

  const allSixCategories = [
    "GROCERIES",
    "CLEANING",
    "TRANSPORT",
    "SERVICES",
    "CLOTHING_SHOES",
    "OTHER",
  ];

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
