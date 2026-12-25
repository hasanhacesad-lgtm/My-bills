const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const PROJECT_ID = process.env.GCP_PROJECT || process.env.GCLOUD_PROJECT || "";
const NAMED_DATABASE_ID = "ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d";
const EXPECTED_RULES_SHA256 = "467ea08d061f5ea401a39d0aa112122dd810af338347459c320271b89166c33e";
const ALICE_UID = "alice_h3b_123";
const BOB_UID = "bob_h3b_456";

const rawEmulatorHost = process.env.FIRESTORE_EMULATOR_HOST || "";
const [emulatorHost, emulatorPortStr] = rawEmulatorHost.split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

// Fail-closed local emulator isolation guards
if (PROJECT_ID !== "demo-no-project") {
  throw new Error(`Refusing to run H3-B rules tests against non-demo project: '${PROJECT_ID}'`);
}
if (emulatorHost !== "127.0.0.1" && emulatorHost !== "localhost") {
  throw new Error(`Refusing to connect to non-localhost emulator host: '${rawEmulatorHost}'`);
}
if (!Number.isInteger(emulatorPort) || emulatorPort <= 0 || emulatorPort > 65535) {
  throw new Error(`Invalid FIRESTORE_EMULATOR_HOST port: '${rawEmulatorHost}'`);
}

const RULES_PATH = path.resolve(process.env.CANDIDATE_RULES_PATH || path.join(__dirname, "firestore.rules"));
const RULES_RAW = fs.readFileSync(RULES_PATH);
const RULES_SHA256 = crypto.createHash("sha256").update(RULES_RAW).digest("hex");
if (RULES_SHA256 !== EXPECTED_RULES_SHA256) {
  throw new Error(`firestore.rules SHA-256 mismatch: expected ${EXPECTED_RULES_SHA256}, got ${RULES_SHA256}`);
}
const RULES_TEXT = RULES_RAW.toString("utf8");

const ALL_SIX_CATEGORIES = [
  "GROCERIES",
  "CLEANING",
  "TRANSPORT",
  "SERVICES",
  "CLOTHING_SHOES",
  "OTHER",
];
const VALID_CURRENCIES = new Set(["TRY", "USD", "EUR", "CUSTOM"]);
const VALID_CATEGORIES = new Set(ALL_SIX_CATEGORIES);
const MAX_AMOUNT_MINOR = 10_000_000_000n;
const MAX_QUANTITY = 999_999n;

let testEnv;

function pastDate(msAgo = 5000) {
  return new Date(Date.now() - msAgo);
}

function invoiceRef(db, uid, invoiceId) {
  return db.collection("users").doc(uid).collection("invoices").doc(invoiceId);
}

function lineItemRef(db, uid, invoiceId, slotId) {
  return invoiceRef(db, uid, invoiceId).collection("lineItems").doc(String(slotId));
}

async function assertPermissionDenied(promise, label) {
  const err = await assertFails(promise);
  const code = String(err?.code || err?.message || "").toLowerCase();
  const isPermDenied =
    code.includes("permission-denied") ||
    code.includes("permission_denied") ||
    err?.code === 7;
  assert.equal(
    isPermDenied,
    true,
    `Expected permission-denied for [${label}], got code='${err?.code}' msg='${err?.message}'`
  );
}

function buildV2Parent({
  userId = ALICE_UID,
  revision = 1,
  itemCount = 1,
  invoiceDateMs = 1735000000000,
  currencyCode = "TRY",
  customCurrencyLabel = undefined,
  hasReceiptPhoto = false,
  receiptPhotoUri = undefined,
  notes = undefined,
  createdAt = pastDate(15000),
  updatedAt = pastDate(5000),
} = {}) {
  const doc = {
    userId,
    schemaVersion: 2,
    state: "ACTIVE",
    revision,
    itemCount,
    invoiceDateMs,
    currencyCode,
    hasReceiptPhoto,
    createdAt,
    updatedAt,
  };
  if (customCurrencyLabel !== undefined) doc.customCurrencyLabel = customCurrencyLabel;
  if (receiptPhotoUri !== undefined) doc.receiptPhotoUri = receiptPhotoUri;
  if (notes !== undefined) doc.notes = notes;
  return doc;
}

function buildV2Tombstone({
  userId = ALICE_UID,
  revision = 2,
  createdAt = pastDate(15000),
  updatedAt = pastDate(1000),
  deletedAt = pastDate(1000),
} = {}) {
  return {
    userId,
    schemaVersion: 2,
    state: "DELETED",
    revision,
    itemCount: 0,
    createdAt,
    updatedAt,
    deletedAt,
  };
}

function buildV2Row({
  userId = ALICE_UID,
  invoiceId,
  slot,
  revision = 1,
  name = `منتج ${slot + 1}`,
  category = ALL_SIX_CATEGORIES[slot % ALL_SIX_CATEGORIES.length],
  quantity = (slot % 3) + 1,
  unitPriceMinor = 1050 + slot * 100,
  updatedAt = pastDate(5000),
}) {
  return {
    userId,
    invoiceId,
    slot,
    revision,
    name,
    category,
    quantity,
    unitPriceMinor,
    updatedAt,
  };
}

function buildValidRows(invoiceId, count, revision, updatedAt, userId = ALICE_UID) {
  return Array.from({ length: count }, (_, slot) =>
    buildV2Row({ userId, invoiceId, slot, revision, updatedAt })
  );
}

async function commitV2Write(db, uid, invoiceId, parentPayload, rows, deleteSlots = []) {
  const batch = db.batch();
  batch.set(invoiceRef(db, uid, invoiceId), parentPayload);
  for (const row of rows) {
    batch.set(lineItemRef(db, uid, invoiceId, row.slot), row);
  }
  for (const slot of deleteSlots) {
    batch.delete(lineItemRef(db, uid, invoiceId, slot));
  }
  await batch.commit();
}

/**
 * BigInt fail-closed V2 assembler mirroring native Kotlin validation rules.
 * Always performs multiplication and cumulative sums in BigInt BEFORE any conversion.
 */
function assembleV2StrictBigInt(parentId, parentData, rawRowDocs, expectedUid) {
  if (!parentData || typeof parentData !== "object") {
    return { ok: false, reason: "missing_parent" };
  }
  if (parentData.schemaVersion !== 2) {
    return { ok: false, reason: "not_v2" };
  }
  if (parentData.userId !== expectedUid) {
    return { ok: false, reason: "owner_mismatch" };
  }
  if (parentData.state === "DELETED") {
    if (parentData.itemCount !== 0 || !Number.isInteger(parentData.revision) || parentData.revision < 2) {
      return { ok: false, reason: "malformed_tombstone" };
    }
    return {
      ok: true,
      tombstone: true,
      residualCount: rawRowDocs.length,
    };
  }
  if (parentData.state !== "ACTIVE") {
    return { ok: false, reason: "invalid_state" };
  }
  if (!Number.isInteger(parentData.revision) || parentData.revision < 1) {
    return { ok: false, reason: "invalid_revision" };
  }
  if (!Number.isInteger(parentData.itemCount) || parentData.itemCount < 1 || parentData.itemCount > 30) {
    return { ok: false, reason: "invalid_item_count" };
  }
  if (!VALID_CURRENCIES.has(parentData.currencyCode)) {
    return { ok: false, reason: "invalid_currency" };
  }
  if (rawRowDocs.length !== parentData.itemCount) {
    return {
      ok: false,
      reason: `row_count_mismatch(expected=${parentData.itemCount},actual=${rawRowDocs.length})`,
    };
  }

  const seenSlots = new Set();
  let aggregateMinor = 0n;
  const rows = [];

  for (const { id, data } of rawRowDocs) {
    if (!data || typeof data !== "object") {
      return { ok: false, reason: `corrupt_row_${id}` };
    }
    if (data.userId !== expectedUid || data.invoiceId !== parentId) {
      return { ok: false, reason: `foreign_row_${id}` };
    }
    if (!Number.isInteger(data.slot) || String(data.slot) !== id || data.slot < 0 || data.slot >= parentData.itemCount) {
      return { ok: false, reason: `invalid_slot_${id}` };
    }
    if (seenSlots.has(data.slot)) {
      return { ok: false, reason: `duplicate_slot_${data.slot}` };
    }
    if (data.revision !== parentData.revision) {
      return {
        ok: false,
        reason: `stale_or_mixed_revision(slot=${data.slot},expected=${parentData.revision},actual=${data.revision})`,
      };
    }
    if (!VALID_CATEGORIES.has(data.category)) {
      return { ok: false, reason: `invalid_category_${id}` };
    }
    if (!Number.isInteger(data.quantity) || !Number.isInteger(data.unitPriceMinor)) {
      return { ok: false, reason: `non_integer_qty_or_price_${id}` };
    }
    const qty = BigInt(data.quantity);
    const unit = BigInt(data.unitPriceMinor);
    if (qty < 1n || qty > MAX_QUANTITY || unit < 1n || unit > MAX_AMOUNT_MINOR) {
      return { ok: false, reason: `bounds_violation_${id}` };
    }
    const lineTotal = qty * unit;
    if (lineTotal > MAX_AMOUNT_MINOR) {
      return { ok: false, reason: `line_overflow_${id}` };
    }
    aggregateMinor += lineTotal;
    if (aggregateMinor > MAX_AMOUNT_MINOR) {
      return { ok: false, reason: "aggregate_total_exceeds_max" };
    }
    seenSlots.add(data.slot);
    rows.push({ slot: data.slot, name: data.name, category: data.category, lineTotal });
  }

  for (let expectedSlot = 0; expectedSlot < parentData.itemCount; expectedSlot++) {
    if (!seenSlots.has(expectedSlot)) {
      return { ok: false, reason: `missing_slot_${expectedSlot}` };
    }
  }

  rows.sort((a, b) => a.slot - b.slot);
  return {
    ok: true,
    tombstone: false,
    totalMinor: aggregateMinor,
    rows,
  };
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

function toRestValue(val) {
  if (val === null) return { nullValue: null };
  if (val instanceof Date) return { timestampValue: val.toISOString() };
  if (typeof val === "boolean") return { booleanValue: val };
  if (typeof val === "bigint") return { integerValue: val.toString() };
  if (typeof val === "number") {
    return Number.isInteger(val) ? { integerValue: String(val) } : { doubleValue: val };
  }
  if (typeof val === "string") return { stringValue: val };
  throw new Error(`Unsupported Firestore REST value type: ${typeof val}`);
}

function toRestFields(obj) {
  const fields = {};
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined) fields[k] = toRestValue(v);
  }
  return fields;
}

before(async () => {
  const healthResp = await fetch(`http://${emulatorHost}:${emulatorPort}/`).catch((err) => {
    throw new Error(`Local Firestore emulator unreachable at ${emulatorHost}:${emulatorPort}: ${err.message}`);
  });
  if (!healthResp.ok && healthResp.status >= 500) {
    throw new Error(`Local Firestore emulator unhealthy: HTTP ${healthResp.status}`);
  }

  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: RULES_TEXT,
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

// ============================================================================
// H3-B TEST 1: Exhaustive Per-Index 0..29 Create & Update Enforcement + Atomicity
// ============================================================================
test("H3B-1: Every index 0..29 independently enforces malformed row denial on 30-row CREATE and UPDATE leaving exact prior parent+rows intact", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const createdAt = pastDate(30000);
  const t1 = pastDate(15000);
  const t2 = pastDate(10000);

  // Positive counterpart first: valid 30-row CREATE and valid 30-row UPDATE both succeed
  const targetId = "h3b_all_30_target";
  const initialParent = buildV2Parent({ itemCount: 30, revision: 1, createdAt, updatedAt: t1 });
  const initialRows = buildValidRows(targetId, 30, 1, t1);
  await assertSucceeds(commitV2Write(aliceDb, ALICE_UID, targetId, initialParent, initialRows));

  const rev2Parent = buildV2Parent({ itemCount: 30, revision: 2, createdAt, updatedAt: t2 });
  const rev2Rows = buildValidRows(targetId, 30, 2, t2).map((r, i) => ({ ...r, name: `صالح ${i + 1}` }));
  await assertSucceeds(commitV2Write(aliceDb, ALICE_UID, targetId, rev2Parent, rev2Rows));

  // Snapshot exact prior rev2 state before negative update probes
  const priorParentSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, targetId).get());
  const priorRowsSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, targetId).collection("lineItems").get());
  assert.equal(priorParentSnap.data().revision, 2);
  assert.equal(priorRowsSnap.size, 30);

  // For EVERY slot 0..29, poison a distinct field constraint on both 30-row CREATE and 30-row UPDATE
  for (let idx = 0; idx < 30; idx++) {
    const createId = `h3b_bad_create_${idx}`;
    const badCreateParent = buildV2Parent({ itemCount: 30, revision: 1, createdAt, updatedAt: pastDate(4000) });
    const badCreateRows = buildValidRows(createId, 30, 1, pastDate(4000));
    badCreateRows[idx] = {
      ...badCreateRows[idx],
      ...(idx % 5 === 0
        ? { category: "INVALID_CATEGORY" }
        : idx % 5 === 1
          ? { name: "   " }
          : idx % 5 === 2
            ? { quantity: 0 }
            : idx % 5 === 3
              ? { unitPriceMinor: -100 }
              : { extraGhost: true }),
    };

    await assertPermissionDenied(
      commitV2Write(aliceDb, ALICE_UID, createId, badCreateParent, badCreateRows),
      `30-row create poisoned at slot ${idx}`
    );
    const createdCheck = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, createId).get());
    assert.equal(createdCheck.exists, false, `Failed create at slot ${idx} must leave no parent`);

    const badUpdateParent = buildV2Parent({ itemCount: 30, revision: 3, createdAt, updatedAt: pastDate(2000) });
    const badUpdateRows = buildValidRows(targetId, 30, 3, pastDate(2000));
    badUpdateRows[idx] = {
      ...badUpdateRows[idx],
      ...(idx % 4 === 0
        ? { category: "HEALTHCARE" }
        : idx % 4 === 1
          ? { unitPriceMinor: 0 }
          : idx % 4 === 2
            ? { quantity: 1_000_000 }
            : { name: "أ".repeat(81) }),
    };

    await assertPermissionDenied(
      commitV2Write(aliceDb, ALICE_UID, targetId, badUpdateParent, badUpdateRows),
      `30-row update poisoned at slot ${idx}`
    );
  }

  // Verify exact prior rev2 parent and all 30 rows remain completely unchanged after all 30 denied updates
  const afterParentSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, targetId).get());
  const afterRowsSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, targetId).collection("lineItems").get());
  assert.equal(afterParentSnap.data().revision, 2);
  assert.equal(afterParentSnap.data().itemCount, 30);
  assert.equal(afterParentSnap.data().updatedAt.toMillis(), priorParentSnap.data().updatedAt.toMillis());
  assert.equal(afterRowsSnap.size, 30);
  for (const doc of afterRowsSnap.docs) {
    const d = doc.data();
    assert.equal(d.revision, 2);
    assert.equal(d.name, `صالح ${d.slot + 1}`);
  }
});

// ============================================================================
// H3-B TEST 2: Preserved Baseline Non-Invoice Security Coverage (Profile & Income)
// ============================================================================
test("H3B-2: Baseline UserProfile and IncomeRecord field, immutability, unauthenticated, and cross-user protections preserved", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = pastDate(20000);
  const updated = pastDate(5000);

  const profilePayload = {
    userId: ALICE_UID,
    selectedPeriod: "MONTHLY",
    seededDefaults: false,
    createdAt: created,
    updatedAt: created,
  };
  const incomePayload = {
    userId: ALICE_UID,
    amount: 12000.0,
    periodType: "MONTHLY",
    cycleLabel: "ديسمبر",
    cycleStartLabel: "١ ديسمبر",
    source: "راتب شهري",
    recordedAtMs: 1733000000000,
    createdAt: created,
    updatedAt: created,
  };

  // Unauthenticated denied across all paths
  await assertPermissionDenied(unauthDb.collection("users").doc(ALICE_UID).set(profilePayload), "unauth profile set");
  await assertPermissionDenied(unauthDb.collection("users").doc(ALICE_UID).collection("invoices").get(), "unauth invoices list");
  await assertPermissionDenied(unauthDb.collection("users").doc(ALICE_UID).collection("incomes").get(), "unauth incomes list");
  await assertPermissionDenied(
    unauthDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_unauth").set(incomePayload),
    "unauth income set"
  );

  // UserProfile create, immutable createdAt denial, cross-user update/delete denial, owner delete
  const aliceProfileRef = aliceDb.collection("users").doc(ALICE_UID);
  await assertSucceeds(aliceProfileRef.set(profilePayload));
  await assertPermissionDenied(
    aliceProfileRef.update({ createdAt: pastDate(1000), updatedAt: pastDate(1000) }),
    "profile createdAt mutation"
  );
  await assertPermissionDenied(
    aliceProfileRef.update({ selectedPeriod: "YEARLY", updatedAt: pastDate(1000) }),
    "profile invalid period"
  );
  await assertPermissionDenied(
    bobDb.collection("users").doc(ALICE_UID).update({ selectedPeriod: "WEEKLY", updatedAt: pastDate(1000) }),
    "bob profile update"
  );
  await assertPermissionDenied(
    bobDb.collection("users").doc(ALICE_UID).delete(),
    "bob profile delete"
  );

  // IncomeRecord CRUD, partial update, field bounds, immutability, cross-user isolation
  const aliceIncomeRef = aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_main");
  await assertSucceeds(aliceIncomeRef.set(incomePayload));
  await assertSucceeds(aliceIncomeRef.update({ amount: 12500.5, updatedAt: updated }));
  await assertPermissionDenied(
    aliceIncomeRef.update({ createdAt: pastDate(1000), updatedAt: pastDate(1000) }),
    "income createdAt mutation"
  );
  await assertPermissionDenied(
    aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_zero").set({
      ...incomePayload,
      amount: 0,
    }),
    "income zero amount"
  );
  await assertPermissionDenied(
    aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_overmax").set({
      ...incomePayload,
      amount: 100000001,
    }),
    "income over-max amount"
  );
  await assertPermissionDenied(
    aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_spoof").set({
      ...incomePayload,
      userId: BOB_UID,
    }),
    "income userId spoof"
  );
  await assertPermissionDenied(
    bobDb.collection("users").doc(ALICE_UID).collection("incomes").get(),
    "bob income list"
  );
  await assertPermissionDenied(
    bobDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_main").update({
      amount: 1.0,
      updatedAt: pastDate(500),
    }),
    "bob income update"
  );
  await assertPermissionDenied(
    bobDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_main").delete(),
    "bob income delete"
  );
  await assertSucceeds(aliceIncomeRef.delete());
  await assertSucceeds(aliceProfileRef.delete());
});

// ============================================================================
// H3-B TEST 3: Extreme BigInt Arithmetic & Disclosed Cross-Doc Reader Rejections
// ============================================================================
test("H3B-3: Extreme multiplication beyond MAX_SAFE_INTEGER denied by rules; aggregate >10B, missing/stale middle rows, bad counts/slots, and partial tombstone residuals handled fail-closed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const createdAt = pastDate(20000);
  const updatedAt = pastDate(5000);

  // 1. Exact BigInt proof: 999999 * 10^10 = 9999990000000000n > Number.MAX_SAFE_INTEGER (9007199254740991n)
  const extremeProduct = 999999n * 10_000_000_000n;
  assert.equal(extremeProduct > BigInt(Number.MAX_SAFE_INTEGER), true);
  assert.equal(extremeProduct <= 9_223_372_036_854_775_807n, true);

  // Rules reject extreme multiplication (999999 * 10^10 > 10^10)
  await assertPermissionDenied(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_extreme_mul",
      buildV2Parent({ itemCount: 1, revision: 1, createdAt, updatedAt }),
      [buildV2Row({ invoiceId: "inv_extreme_mul", slot: 0, revision: 1, quantity: 999999, unitPriceMinor: 10_000_000_000, updatedAt })]
    ),
    "extreme 999999 * 10^10 product"
  );

  // Exact upper boundary: 2 * 5_000_000_000 = 10_000_000_000 succeeds; 2 * 5_000_000_001 denied
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_exact_max",
      buildV2Parent({ itemCount: 1, revision: 1, createdAt, updatedAt }),
      [buildV2Row({ invoiceId: "inv_exact_max", slot: 0, revision: 1, quantity: 2, unitPriceMinor: 5_000_000_000, updatedAt })]
    )
  );
  await assertPermissionDenied(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_over_by_2",
      buildV2Parent({ itemCount: 1, revision: 1, createdAt, updatedAt }),
      [buildV2Row({ invoiceId: "inv_over_by_2", slot: 0, revision: 1, quantity: 2, unitPriceMinor: 5_000_000_001, updatedAt })]
    ),
    "2 * 5_000_000_001 exceeds 10^10"
  );

  // 2. Disclosed limitation: aggregate > 10B across 2 valid rows (6B + 5B = 11B) — rules allow per-row, reader MUST reject fail-closed
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_agg_over",
      buildV2Parent({ itemCount: 2, revision: 1, createdAt, updatedAt }),
      [
        buildV2Row({ invoiceId: "inv_agg_over", slot: 0, revision: 1, quantity: 1, unitPriceMinor: 6_000_000_000, updatedAt }),
        buildV2Row({ invoiceId: "inv_agg_over", slot: 1, revision: 1, quantity: 1, unitPriceMinor: 5_000_000_000, updatedAt }),
      ]
    )
  );
  {
    const pSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_agg_over").get());
    const rSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_agg_over").collection("lineItems").get());
    const asm = assembleV2StrictBigInt(
      "inv_agg_over",
      pSnap.data(),
      rSnap.docs.map((d) => ({ id: d.id, data: d.data() })),
      ALICE_UID
    );
    assert.equal(asm.ok, false);
    assert.equal(asm.reason, "aggregate_total_exceeds_max");
  }

  // 3. Disclosed limitation: missing middle row (slots 0 and 2 written, slot 1 omitted for itemCount=3) -> reader rejects
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_missing_mid",
      buildV2Parent({ itemCount: 3, revision: 1, createdAt, updatedAt }),
      [
        buildV2Row({ invoiceId: "inv_missing_mid", slot: 0, revision: 1, updatedAt }),
        buildV2Row({ invoiceId: "inv_missing_mid", slot: 2, revision: 1, updatedAt }),
      ]
    )
  );
  {
    const pSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_missing_mid").get());
    const rSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_missing_mid").collection("lineItems").get());
    const asm = assembleV2StrictBigInt(
      "inv_missing_mid",
      pSnap.data(),
      rSnap.docs.map((d) => ({ id: d.id, data: d.data() })),
      ALICE_UID
    );
    assert.equal(asm.ok, false);
    assert.match(asm.reason, /row_count_mismatch/);
  }

  // 4. Disclosed limitation: stale middle row (rev 2 updates slots 0 and 2 only, slot 1 remains rev 1) -> reader rejects
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_stale_mid",
      buildV2Parent({ itemCount: 3, revision: 1, createdAt, updatedAt }),
      buildValidRows("inv_stale_mid", 3, 1, updatedAt)
    )
  );
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_stale_mid",
      buildV2Parent({ itemCount: 3, revision: 2, createdAt, updatedAt: pastDate(2000) }),
      [
        buildV2Row({ invoiceId: "inv_stale_mid", slot: 0, revision: 2, updatedAt: pastDate(2000) }),
        buildV2Row({ invoiceId: "inv_stale_mid", slot: 2, revision: 2, updatedAt: pastDate(2000) }),
      ]
    )
  );
  {
    const pSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_stale_mid").get());
    const rSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_stale_mid").collection("lineItems").get());
    const asm = assembleV2StrictBigInt(
      "inv_stale_mid",
      pSnap.data(),
      rSnap.docs.map((d) => ({ id: d.id, data: d.data() })),
      ALICE_UID
    );
    assert.equal(asm.ok, false);
    assert.match(asm.reason, /stale_or_mixed_revision/);
  }

  // 5. Invalid count & slot IDs rejected by rules (itemCount 0, itemCount 31, non-canonical slot "00", slot "30")
  await assertPermissionDenied(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_bad_count_0",
      buildV2Parent({ itemCount: 0, revision: 1, createdAt, updatedAt }),
      []
    ),
    "itemCount 0"
  );
  await assertPermissionDenied(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_bad_count_31",
      buildV2Parent({ itemCount: 31, revision: 1, createdAt, updatedAt }),
      buildValidRows("inv_bad_count_31", 30, 1, updatedAt)
    ),
    "itemCount 31"
  );
  {
    const batch = aliceDb.batch();
    batch.set(invoiceRef(aliceDb, ALICE_UID, "inv_bad_slot_id"), buildV2Parent({ itemCount: 1, revision: 1, createdAt, updatedAt }));
    batch.set(
      invoiceRef(aliceDb, ALICE_UID, "inv_bad_slot_id").collection("lineItems").doc("00"),
      buildV2Row({ invoiceId: "inv_bad_slot_id", slot: 0, revision: 1, updatedAt })
    );
    await assertPermissionDenied(batch.commit(), "non-canonical slot ID '00'");
  }

  // 6. Dangling partial tombstone residual (malicious owner deletes slot 0 only on 2-row delete, leaving residual slot 1)
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_partial_tomb",
      buildV2Parent({ itemCount: 2, revision: 1, createdAt, updatedAt }),
      buildValidRows("inv_partial_tomb", 2, 1, updatedAt)
    )
  );
  await assertSucceeds(
    commitV2Write(
      aliceDb,
      ALICE_UID,
      "inv_partial_tomb",
      buildV2Tombstone({ revision: 2, createdAt, updatedAt: pastDate(1500), deletedAt: pastDate(1500) }),
      [],
      [0] // Intentionally omits slot 1 to simulate malicious partial tombstone
    )
  );
  {
    const pSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_partial_tomb").get());
    const rSnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_partial_tomb").collection("lineItems").get());
    const asm = assembleV2StrictBigInt(
      "inv_partial_tomb",
      pSnap.data(),
      rSnap.docs.map((d) => ({ id: d.id, data: d.data() })),
      ALICE_UID
    );
    assert.equal(asm.ok, true);
    assert.equal(asm.tombstone, true);
    assert.equal(asm.residualCount, 1);

    // Non-owner cannot delete residual; owner authorized cleanup succeeds
    await assertPermissionDenied(lineItemRef(bobDb, ALICE_UID, "inv_partial_tomb", 1).delete(), "bob residual delete");
    await assertSucceeds(lineItemRef(aliceDb, ALICE_UID, "inv_partial_tomb", 1).delete());
    const rAfter = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "inv_partial_tomb").collection("lineItems").get());
    assert.equal(rAfter.size, 0);
  }
});

// ============================================================================
// H3-B TEST 4: Exact Named Database Atomic Commit Scenario (REST documents:commit)
// ============================================================================
test("H3B-4: Named database (ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d) atomic 30-row create, shrink 30->2, late-row deny rollback, delete, and cross-user denial", async () => {
  const baseUrl = `http://${emulatorHost}:${emulatorPort}`;
  const dbResource = `projects/${PROJECT_ID}/databases/${NAMED_DATABASE_ID}`;
  const docsRoot = `${dbResource}/documents`;
  const aliceToken = makeEmulatorAuthToken(ALICE_UID);
  const bobToken = makeEmulatorAuthToken(BOB_UID);

  // Explicitly load exact root firestore.rules onto named DB
  const loadResp = await fetch(`${baseUrl}/emulator/v1/${dbResource}:securityRules`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ rules: { files: [{ name: "firestore.rules", content: RULES_TEXT }] } }),
  });
  assert.equal(loadResp.status, 200, "Failed to load exact firestore.rules onto named database");

  // Clear named DB before test
  const clearResp = await fetch(`${baseUrl}/emulator/v1/${dbResource}/documents`, { method: "DELETE" });
  assert.equal(clearResp.status, 200);

  // Unauthenticated read must return 403
  const unauthResp = await fetch(`${baseUrl}/v1/${docsRoot}/users/${ALICE_UID}/invoices/named_atomic_30`);
  assert.equal(unauthResp.status, 403);

  async function restCommit(writes, token) {
    return fetch(`${baseUrl}/v1/${docsRoot}:commit`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({ writes }),
    });
  }

  const invId = "named_atomic_30";
  const parentName = `${docsRoot}/users/${ALICE_UID}/invoices/${invId}`;
  const createdAt = pastDate(20000);
  const t1 = pastDate(10000);

  // 1. Atomic 30-row V2 CREATE commit (31 writes)
  const createWrites = [
    {
      update: {
        name: parentName,
        fields: toRestFields(buildV2Parent({ itemCount: 30, revision: 1, createdAt, updatedAt: t1 })),
      },
    },
    ...buildValidRows(invId, 30, 1, t1).map((row) => ({
      update: {
        name: `${parentName}/lineItems/${row.slot}`,
        fields: toRestFields(row),
      },
    })),
  ];
  const createResp = await restCommit(createWrites, aliceToken);
  assert.equal(createResp.status, 200, `Named DB 30-row atomic create failed: ${await createResp.clone().text()}`);

  // 2. Denied malformed slot 29 UPDATE commit -> HTTP 403 and rev remains 1
  const tBad = pastDate(7000);
  const badRows = buildValidRows(invId, 30, 2, tBad);
  badRows[29] = { ...badRows[29], category: "FORBIDDEN_CAT" };
  const badUpdateResp = await restCommit(
    [
      {
        update: {
          name: parentName,
          fields: toRestFields(buildV2Parent({ itemCount: 30, revision: 2, createdAt, updatedAt: tBad })),
        },
      },
      ...badRows.map((row) => ({
        update: {
          name: `${parentName}/lineItems/${row.slot}`,
          fields: toRestFields(row),
        },
      })),
    ],
    aliceToken
  );
  assert.equal(badUpdateResp.status, 403);

  const checkAfterBad = await fetch(`${baseUrl}/v1/${parentName}`, {
    headers: { Authorization: `Bearer ${aliceToken}` },
  });
  assert.equal(checkAfterBad.status, 200);
  const checkAfterBadJson = await checkAfterBad.json();
  assert.equal(checkAfterBadJson.fields.revision.integerValue, "1");

  // 3. Atomic shrink 30 -> 2 commit (rev 2: 3 writes + 28 deletes)
  const t2 = pastDate(5000);
  const shrinkWrites = [
    {
      update: {
        name: parentName,
        fields: toRestFields(buildV2Parent({ itemCount: 2, revision: 2, createdAt, updatedAt: t2 })),
      },
    },
    ...buildValidRows(invId, 2, 2, t2).map((row) => ({
      update: {
        name: `${parentName}/lineItems/${row.slot}`,
        fields: toRestFields(row),
      },
    })),
    ...Array.from({ length: 28 }, (_, i) => ({
      delete: `${parentName}/lineItems/${i + 2}`,
    })),
  ];
  const shrinkResp = await restCommit(shrinkWrites, aliceToken);
  assert.equal(shrinkResp.status, 200, `Named DB shrink 30->2 failed: ${await shrinkResp.clone().text()}`);

  // Verify Bob denied on named DB parent and lineItems
  const bobParentResp = await fetch(`${baseUrl}/v1/${parentName}`, {
    headers: { Authorization: `Bearer ${bobToken}` },
  });
  assert.equal(bobParentResp.status, 403);
  const bobRowResp = await fetch(`${baseUrl}/v1/${parentName}/lineItems/0`, {
    headers: { Authorization: `Bearer ${bobToken}` },
  });
  assert.equal(bobRowResp.status, 403);

  // 4. Atomic logical tombstone delete (rev 3: 1 parent write + 2 deletes)
  const t3 = pastDate(2000);
  const deleteWrites = [
    {
      update: {
        name: parentName,
        fields: toRestFields(buildV2Tombstone({ revision: 3, createdAt, updatedAt: t3, deletedAt: t3 })),
      },
    },
    { delete: `${parentName}/lineItems/0` },
    { delete: `${parentName}/lineItems/1` },
  ];
  const deleteResp = await restCommit(deleteWrites, aliceToken);
  assert.equal(deleteResp.status, 200, `Named DB tombstone delete failed: ${await deleteResp.clone().text()}`);

  const tombSnap = await fetch(`${baseUrl}/v1/${parentName}`, {
    headers: { Authorization: `Bearer ${aliceToken}` },
  });
  assert.equal(tombSnap.status, 200);
  const tombJson = await tombSnap.json();
  assert.equal(tombJson.fields.state.stringValue, "DELETED");
  assert.equal(tombJson.fields.itemCount.integerValue, "0");
  assert.equal("invoiceDateMs" in tombJson.fields, false);
});
