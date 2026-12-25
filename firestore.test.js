"use strict";

const { test, before, after, beforeEach } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const crypto = require("node:crypto");

let testing;
try {
  testing = require("@firebase/rules-unit-testing");
} catch {
  testing = require("/usr/local/lib/node_modules/@firebase/rules-unit-testing");
}
const { initializeTestEnvironment, assertSucceeds, assertFails } = testing;

// ============================================================================
// Fail-Closed Local Emulator Configuration & Guardrails
// ============================================================================
const PROJECT_ID = process.env.GCP_PROJECT || process.env.GCLOUD_PROJECT || "demo-no-project";
const NAMED_DB_ID = "ai-studio-android-9349abd8-83b0-4146-8a1c-bf3837e5e81d";
const RULES_PATH = process.env.CANDIDATE_RULES_PATH
  ? path.resolve(process.env.CANDIDATE_RULES_PATH)
  : fs.existsSync(path.resolve(__dirname, "My-Bills-H3-A-candidate.rules"))
    ? path.resolve(__dirname, "My-Bills-H3-A-candidate.rules")
    : path.resolve(__dirname, "candidate.rules");
const RULES_SOURCE = fs.readFileSync(RULES_PATH, "utf8");
const RULES_SHA256 = crypto.createHash("sha256").update(RULES_SOURCE, "utf8").digest("hex");

function assertIsolatedLocalEmulatorConfig() {
  assert.equal(
    PROJECT_ID,
    "demo-no-project",
    `Refusing to run against non-demo project: ${PROJECT_ID}`
  );
  const rawHost = process.env.FIRESTORE_EMULATOR_HOST;
  assert.ok(rawHost, "FIRESTORE_EMULATOR_HOST must be set; failing closed.");
  const parts = rawHost.split(":");
  assert.equal(parts.length, 2, `Invalid FIRESTORE_EMULATOR_HOST: ${rawHost}`);
  const [host, portStr] = parts;
  assert.ok(
    host === "127.0.0.1" || host === "localhost",
    `Refusing non-local emulator host: ${host}`
  );
  const port = Number(portStr);
  assert.ok(Number.isInteger(port) && port > 0 && port < 65536, `Invalid emulator port: ${portStr}`);
  return { host, port, baseUrl: `http://${host}:${port}` };
}

const EMULATOR = assertIsolatedLocalEmulatorConfig();

const CATEGORIES = [
  "GROCERIES",
  "CLEANING",
  "TRANSPORT",
  "SERVICES",
  "CLOTHING_SHOES",
  "OTHER",
];

const MAX_LINE_ITEMS = 30;
const MAX_AMOUNT_MINOR = 10_000_000_000; // 100,000,000.00 major units
const MAX_QUANTITY = 999_999;

const ALICE_UID = "user_alice_h3a";
const BOB_UID = "user_bob_h3a";

let testEnv;

// ============================================================================
// Exact Permission-Denied Assertion Helper
// ============================================================================
async function assertPermissionDenied(promise, label = "operation") {
  let failed = false;
  let capturedErr = null;
  try {
    await promise;
  } catch (err) {
    failed = true;
    capturedErr = err;
  }
  assert.equal(failed, true, `Expected ${label} to be denied, but it succeeded.`);
  const code = String(capturedErr?.code || "");
  const msg = String(capturedErr?.message || "");
  assert.ok(
    code.includes("permission-denied") ||
      code === "7" ||
      msg.includes("PERMISSION_DENIED") ||
      msg.includes("permission-denied"),
    `Expected permission-denied for ${label}, got code="${code}" msg="${msg}"`
  );
  return capturedErr;
}

function pastDate(offsetMs = 5000) {
  return new Date(Date.now() - offsetMs);
}

// ============================================================================
// Candidate V2 Payload Builders
// ============================================================================
function buildV2Parent({
  userId = ALICE_UID,
  revision = 1,
  itemCount = 1,
  invoiceDateMs = 1735000000000,
  currencyCode = "TRY",
  customCurrencyLabel,
  hasReceiptPhoto = false,
  receiptPhotoUri,
  notes,
  createdAt = pastDate(10000),
  updatedAt = pastDate(2000),
  state = "ACTIVE",
  schemaVersion = 2,
} = {}) {
  const doc = {
    userId,
    schemaVersion,
    state,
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
  createdAt = pastDate(10000),
  updatedAt = pastDate(1500),
  deletedAt = pastDate(1500),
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
  name,
  category,
  quantity = 2,
  unitPriceMinor = 1250,
  updatedAt = pastDate(2000),
}) {
  return {
    userId,
    invoiceId,
    slot,
    revision,
    name: name !== undefined ? name : `منتج رقم ${slot + 1}`,
    category: category !== undefined ? category : CATEGORIES[slot % CATEGORIES.length],
    quantity,
    unitPriceMinor,
    updatedAt,
  };
}

function buildModernRows(
  invoiceId,
  count,
  revision = 1,
  { userId = ALICE_UID, updatedAt = pastDate(2000), baseUnitMinor = 1250 } = {}
) {
  const rows = [];
  for (let i = 0; i < count; i++) {
    rows.push(
      buildV2Row({
        userId,
        invoiceId,
        slot: i,
        revision,
        name: `منتج ${i + 1}`,
        category: CATEGORIES[i % CATEGORIES.length],
        quantity: (i % 4) + 1,
        unitPriceMinor: baseUnitMinor + i * 50,
        updatedAt,
      })
    );
  }
  return rows;
}

function invoiceRef(db, uid, invoiceId) {
  return db.collection("users").doc(uid).collection("invoices").doc(invoiceId);
}

function rowRef(db, uid, invoiceId, slotId) {
  return invoiceRef(db, uid, invoiceId).collection("lineItems").doc(String(slotId));
}

async function commitV2Create(db, uid, invoiceId, parentData, rows) {
  const batch = db.batch();
  batch.set(invoiceRef(db, uid, invoiceId), parentData);
  for (const row of rows) {
    batch.set(rowRef(db, uid, invoiceId, String(row.slot)), row);
  }
  await batch.commit();
  return { writes: 1 + rows.length, deletes: 0 };
}

async function commitV2Update(db, uid, invoiceId, parentData, rows, deleteSlots = []) {
  const batch = db.batch();
  batch.set(invoiceRef(db, uid, invoiceId), parentData);
  for (const row of rows) {
    batch.set(rowRef(db, uid, invoiceId, String(row.slot)), row);
  }
  for (const s of deleteSlots) {
    batch.delete(rowRef(db, uid, invoiceId, String(s)));
  }
  await batch.commit();
  return { writes: 1 + rows.length, deletes: deleteSlots.length };
}

async function commitV2LogicalDelete(db, uid, invoiceId, tombstoneData, slotsToDelete) {
  const batch = db.batch();
  batch.set(invoiceRef(db, uid, invoiceId), tombstoneData);
  for (const s of slotsToDelete) {
    batch.delete(rowRef(db, uid, invoiceId, String(s)));
  }
  await batch.commit();
  return { writes: 1, deletes: slotsToDelete.length };
}

// ============================================================================
// Pure Fail-Closed Candidate Reader / Assembler & Analytics Projection
// ============================================================================
function deriveTitleFromNames(names) {
  const cleaned = names.map((s) => s.trim()).filter(Boolean);
  if (cleaned.length === 0) return "";
  const joined = cleaned.join("، ");
  if (joined.length <= 150) return joined;
  let out = "";
  for (const n of cleaned) {
    const sep = out ? "، " : "";
    if (out.length + sep.length + n.length <= 149) {
      out += sep + n;
    } else {
      break;
    }
  }
  return out ? `${out}…` : cleaned[0].slice(0, 150);
}

/**
 * Fail-closed assembler for a single V2 invoice parent + its raw lineItems subcollection docs.
 * Returns { ok: true, invoice } OR { ok: false, reason }.
 * Never projects a partial, mixed-revision, missing-slot, duplicate-slot, foreign, or overflowing record.
 */
function assembleV2Invoice(parentSnap, rowSnaps, expectedUid) {
  if (!parentSnap || !parentSnap.exists) {
    return { ok: false, reason: "MISSING_PARENT" };
  }
  const p = parentSnap.data;
  const invoiceId = parentSnap.id;
  if (p.schemaVersion !== 2) {
    return { ok: false, reason: "NOT_SCHEMA_V2" };
  }
  if (p.state === "DELETED") {
    return { ok: false, reason: "TOMBSTONE_DELETED" };
  }
  if (p.state !== "ACTIVE") {
    return { ok: false, reason: "INVALID_STATE" };
  }
  if (expectedUid && p.userId !== expectedUid) {
    return { ok: false, reason: "FOREIGN_PARENT_OWNER" };
  }
  if (!Number.isInteger(p.revision) || p.revision < 1) {
    return { ok: false, reason: "INVALID_REVISION" };
  }
  if (!Number.isInteger(p.itemCount) || p.itemCount < 1 || p.itemCount > MAX_LINE_ITEMS) {
    return { ok: false, reason: "INVALID_ITEM_COUNT" };
  }
  if (!["TRY", "USD", "EUR", "CUSTOM"].includes(p.currencyCode)) {
    return { ok: false, reason: "INVALID_CURRENCY" };
  }
  if (
    p.currencyCode === "CUSTOM" &&
    (typeof p.customCurrencyLabel !== "string" || p.customCurrencyLabel.trim().length === 0)
  ) {
    return { ok: false, reason: "MISSING_CUSTOM_CURRENCY_LABEL" };
  }

  // Must match exact row count (no missing slots, no extra/stale unremoved slots)
  if (!Array.isArray(rowSnaps) || rowSnaps.length !== p.itemCount) {
    return { ok: false, reason: `ROW_COUNT_MISMATCH(expected=${p.itemCount},actual=${rowSnaps?.length})` };
  }

  const bySlot = new Map();
  for (const rs of rowSnaps) {
    const r = rs.data;
    if (!r || typeof r !== "object") {
      return { ok: false, reason: "MALFORMED_ROW_OBJECT" };
    }
    if (r.userId !== p.userId || r.invoiceId !== invoiceId) {
      return { ok: false, reason: "FOREIGN_ROW_OWNERSHIP" };
    }
    if (r.revision !== p.revision) {
      return { ok: false, reason: `REVISION_MISMATCH(parent=${p.revision},row=${r.revision},slot=${rs.id})` };
    }
    if (!Number.isInteger(r.slot) || r.slot < 0 || r.slot >= p.itemCount || rs.id !== String(r.slot)) {
      return { ok: false, reason: `SLOT_IDENTITY_MISMATCH(docId=${rs.id},slot=${r.slot})` };
    }
    if (bySlot.has(r.slot)) {
      return { ok: false, reason: `DUPLICATE_SLOT(${r.slot})` };
    }
    if (typeof r.name !== "string" || r.name.trim().length === 0 || r.name.length > 80) {
      return { ok: false, reason: "INVALID_ROW_NAME" };
    }
    if (!CATEGORIES.includes(r.category)) {
      return { ok: false, reason: "INVALID_ROW_CATEGORY" };
    }
    if (!Number.isInteger(r.quantity) || r.quantity < 1 || r.quantity > MAX_QUANTITY) {
      return { ok: false, reason: "INVALID_ROW_QUANTITY" };
    }
    if (!Number.isInteger(r.unitPriceMinor) || r.unitPriceMinor < 1 || r.unitPriceMinor > MAX_AMOUNT_MINOR) {
      return { ok: false, reason: "INVALID_ROW_UNIT_PRICE" };
    }
    const lineTotalBig = BigInt(r.quantity) * BigInt(r.unitPriceMinor);
    if (lineTotalBig <= 0n || lineTotalBig > BigInt(MAX_AMOUNT_MINOR)) {
      return { ok: false, reason: "ROW_LINE_TOTAL_OVERFLOW" };
    }
    bySlot.set(r.slot, {
      slot: r.slot,
      name: r.name,
      category: r.category,
      quantity: r.quantity,
      unitPriceMinor: r.unitPriceMinor,
      lineTotalMinor: Number(lineTotalBig),
    });
  }

  // Ensure every contiguous slot 0..itemCount-1 is present
  const orderedRows = [];
  let totalMinorBig = 0n;
  const categoriesInOrder = [];
  const categoryTotalsMinor = {};
  for (let i = 0; i < p.itemCount; i++) {
    if (!bySlot.has(i)) {
      return { ok: false, reason: `MISSING_SLOT(${i})` };
    }
    const row = bySlot.get(i);
    totalMinorBig += BigInt(row.lineTotalMinor);
    if (totalMinorBig > BigInt(MAX_AMOUNT_MINOR)) {
      return { ok: false, reason: "INVOICE_AGGREGATE_OVERFLOW" };
    }
    if (!categoriesInOrder.includes(row.category)) {
      categoriesInOrder.push(row.category);
    }
    categoryTotalsMinor[row.category] = (categoryTotalsMinor[row.category] || 0) + row.lineTotalMinor;
    orderedRows.push(row);
  }

  const currencyKey =
    p.currencyCode === "CUSTOM" ? `CUSTOM:${p.customCurrencyLabel.trim()}` : p.currencyCode;

  return {
    ok: true,
    invoice: {
      id: invoiceId,
      schemaVersion: 2,
      userId: p.userId,
      revision: p.revision,
      itemCount: p.itemCount,
      invoiceDateMs: p.invoiceDateMs,
      currencyCode: p.currencyCode,
      customCurrencyLabel: p.customCurrencyLabel ?? null,
      currencyKey,
      title: deriveTitleFromNames(orderedRows.map((x) => x.name)),
      totalMinor: Number(totalMinorBig),
      categories: categoriesInOrder,
      categoryTotalsMinor,
      rows: orderedRows,
    },
  };
}

function projectCurrencyIsolatedAnalytics(assembledInvoices) {
  const byCurrency = {};
  for (const inv of assembledInvoices) {
    const key = inv.currencyKey;
    if (!byCurrency[key]) {
      byCurrency[key] = { totalMinor: 0, invoiceCount: 0, categoriesMinor: {} };
    }
    byCurrency[key].totalMinor += inv.totalMinor;
    byCurrency[key].invoiceCount += 1;
    for (const [cat, minor] of Object.entries(inv.categoryTotalsMinor)) {
      byCurrency[key].categoriesMinor[cat] = (byCurrency[key].categoriesMinor[cat] || 0) + minor;
    }
  }
  return byCurrency;
}

async function readV2InvoiceRaw(db, uid, invoiceId) {
  const pSnap = await invoiceRef(db, uid, invoiceId).get();
  const rowsSnap = await invoiceRef(db, uid, invoiceId).collection("lineItems").get();
  return {
    parent: { id: pSnap.id, exists: pSnap.exists, data: pSnap.exists ? pSnap.data() : null },
    rows: rowsSnap.docs.map((d) => ({ id: d.id, exists: true, data: d.data() })),
  };
}

// ============================================================================
// Named-Database Emulator REST Helpers (Explicit Rules Loading + Commit)
// ============================================================================
function makeSyntheticAuthToken(uid) {
  const header = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const payload = Buffer.from(
    JSON.stringify({
      sub: uid,
      user_id: uid,
      iss: `https://securetoken.google.com/${PROJECT_ID}`,
      aud: PROJECT_ID,
      iat: Math.floor(Date.now() / 1000) - 60,
      exp: Math.floor(Date.now() / 1000) + 3600,
    })
  ).toString("base64url");
  return `${header}.${payload}.`;
}

async function loadRulesOnNamedDb(dbId) {
  const url = `${EMULATOR.baseUrl}/emulator/v1/projects/${PROJECT_ID}/databases/${dbId}:securityRules`;
  const resp = await fetch(url, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      rules: { files: [{ name: "candidate.rules", content: RULES_SOURCE }] },
    }),
  });
  const text = await resp.text();
  assert.equal(resp.status, 200, `Failed to load rules onto named DB ${dbId}: ${resp.status} ${text}`);
}

async function clearNamedDb(dbId) {
  const url = `${EMULATOR.baseUrl}/emulator/v1/projects/${PROJECT_ID}/databases/${dbId}/documents`;
  const resp = await fetch(url, { method: "DELETE" });
  assert.equal(resp.status, 200, `Failed to clear named DB ${dbId}: ${resp.status}`);
}

function toRestParentDoc(
  dbId,
  uid,
  invoiceId,
  { revision, itemCount, currencyCode = "CUSTOM", customCurrencyLabel = "SAR", createdAtIso, updatedAtIso }
) {
  const fields = {
    userId: { stringValue: uid },
    schemaVersion: { integerValue: "2" },
    state: { stringValue: "ACTIVE" },
    revision: { integerValue: String(revision) },
    itemCount: { integerValue: String(itemCount) },
    invoiceDateMs: { integerValue: "1735000000000" },
    currencyCode: { stringValue: currencyCode },
    hasReceiptPhoto: { booleanValue: true },
    receiptPhotoUri: { stringValue: "https://example.com/receipt_named.jpg" },
    notes: { stringValue: "Named DB 30-row test" },
    createdAt: { timestampValue: createdAtIso },
    updatedAt: { timestampValue: updatedAtIso },
  };
  if (currencyCode === "CUSTOM") {
    fields.customCurrencyLabel = { stringValue: customCurrencyLabel };
  }
  return {
    name: `projects/${PROJECT_ID}/databases/${dbId}/documents/users/${uid}/invoices/${invoiceId}`,
    fields,
  };
}

function toRestTombstoneDoc(dbId, uid, invoiceId, { revision, createdAtIso, updatedAtIso, deletedAtIso }) {
  return {
    name: `projects/${PROJECT_ID}/databases/${dbId}/documents/users/${uid}/invoices/${invoiceId}`,
    fields: {
      userId: { stringValue: uid },
      schemaVersion: { integerValue: "2" },
      state: { stringValue: "DELETED" },
      revision: { integerValue: String(revision) },
      itemCount: { integerValue: "0" },
      createdAt: { timestampValue: createdAtIso },
      updatedAt: { timestampValue: updatedAtIso },
      deletedAt: { timestampValue: deletedAtIso },
    },
  };
}

function toRestRowDoc(
  dbId,
  uid,
  invoiceId,
  { slot, revision, name, category, quantity, unitPriceMinor, updatedAtIso }
) {
  return {
    name: `projects/${PROJECT_ID}/databases/${dbId}/documents/users/${uid}/invoices/${invoiceId}/lineItems/${slot}`,
    fields: {
      userId: { stringValue: uid },
      invoiceId: { stringValue: invoiceId },
      slot: { integerValue: String(slot) },
      revision: { integerValue: String(revision) },
      name: { stringValue: name },
      category: { stringValue: category },
      quantity: { integerValue: String(quantity) },
      unitPriceMinor: { integerValue: String(unitPriceMinor) },
      updatedAt: { timestampValue: updatedAtIso },
    },
  };
}

async function restCommit(dbId, uid, writes) {
  const headers = { "Content-Type": "application/json" };
  if (uid) headers.Authorization = `Bearer ${makeSyntheticAuthToken(uid)}`;
  const resp = await fetch(
    `${EMULATOR.baseUrl}/v1/projects/${PROJECT_ID}/databases/${dbId}/documents:commit`,
    {
      method: "POST",
      headers,
      body: JSON.stringify({ writes }),
    }
  );
  const body = await resp.text();
  return { status: resp.status, body };
}

async function restGet(dbId, uid, docPath) {
  const headers = {};
  if (uid) headers.Authorization = `Bearer ${makeSyntheticAuthToken(uid)}`;
  const resp = await fetch(
    `${EMULATOR.baseUrl}/v1/projects/${PROJECT_ID}/databases/${dbId}/documents/${docPath}`,
    { headers }
  );
  const body = await resp.text();
  return { status: resp.status, body };
}

// ============================================================================
// Lifecycle Hooks
// ============================================================================
before(async () => {
  const ping = await fetch(`${EMULATOR.baseUrl}/`).catch((err) => {
    throw new Error(`Local Firestore emulator unreachable at ${EMULATOR.baseUrl}: ${err.message}`);
  });
  assert.ok(ping.status >= 200 && ping.status < 500, `Unexpected emulator status: ${ping.status}`);

  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      host: EMULATOR.host,
      port: EMULATOR.port,
      rules: RULES_SOURCE,
    },
  });
});

beforeEach(async () => {
  await testEnv.clearFirestore();
});

after(async () => {
  if (testEnv) await testEnv.cleanup();
});

// ============================================================================
// GATE A: Rules Compile & Explicit (default) + Named Database Binding
// ============================================================================
test("Gate A: Rules compile and enforce identical candidate SHA on both (default) and named DB (30-row create/update/invalid-late-row/delete/cross-user)", async () => {
  const diskSha = crypto.createHash("sha256").update(fs.readFileSync(RULES_PATH, "utf8"), "utf8").digest("hex");
  assert.equal(diskSha, RULES_SHA256);

  // 1. Verify (default) database: unauth denied, owner valid control, cross-user denied
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();

  await assertPermissionDenied(invoiceRef(unauthDb, ALICE_UID, "gateA_default").get(), "default unauth get");

  const createdAt = pastDate(8000);
  const updatedAt = pastDate(2000);
  await assertSucceeds(
    commitV2Create(
      aliceDb,
      ALICE_UID,
      "gateA_default",
      buildV2Parent({ itemCount: 1, createdAt, updatedAt }),
      buildModernRows("gateA_default", 1, 1, { updatedAt })
    )
  );
  await assertPermissionDenied(invoiceRef(bobDb, ALICE_UID, "gateA_default").get(), "default cross-user get");
  await assertPermissionDenied(rowRef(bobDb, ALICE_UID, "gateA_default", "0").get(), "default cross-user child get");

  // 2. Explicitly load exact same candidate rules onto named database and prove enforcement
  await loadRulesOnNamedDb(NAMED_DB_ID);
  await clearNamedDb(NAMED_DB_ID);

  const createdIso = pastDate(10000).toISOString();
  const t1Iso = pastDate(4000).toISOString();
  const t2Iso = pastDate(2000).toISOString();
  const t3Iso = pastDate(1000).toISOString();

  // Unauthenticated read denied (proves NOT an implicitly open database)
  const unauthNamed = await restGet(NAMED_DB_ID, null, `users/${ALICE_UID}/invoices/inv_named_30`);
  assert.equal(unauthNamed.status, 403, `Named DB unauth get must be 403, got ${unauthNamed.status}`);

  // Named DB: Full 30-row atomic CREATE (31 writes) with CUSTOM currency + notes + receipt photo
  const createWrites = [
    {
      update: toRestParentDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        revision: 1,
        itemCount: 30,
        createdAtIso: createdIso,
        updatedAtIso: t1Iso,
      }),
      currentDocument: { exists: false },
    },
  ];
  for (let i = 0; i < 30; i++) {
    createWrites.push({
      update: toRestRowDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        slot: i,
        revision: 1,
        name: `Named Item ${i + 1}`,
        category: CATEGORIES[i % 6],
        quantity: 2,
        unitPriceMinor: 1000 + i * 10,
        updatedAtIso: t1Iso,
      }),
      currentDocument: { exists: false },
    });
  }
  const createRes = await restCommit(NAMED_DB_ID, ALICE_UID, createWrites);
  assert.equal(createRes.status, 200, `Named DB 30-row create failed: ${createRes.status} ${createRes.body}`);

  // Cross-user read & write denied on named DB
  const bobReadNamed = await restGet(NAMED_DB_ID, BOB_UID, `users/${ALICE_UID}/invoices/inv_named_30`);
  assert.equal(bobReadNamed.status, 403);
  const bobRowNamed = await restGet(NAMED_DB_ID, BOB_UID, `users/${ALICE_UID}/invoices/inv_named_30/lineItems/29`);
  assert.equal(bobRowNamed.status, 403);

  // Named DB: Full 30-row atomic UPDATE (rev 1 -> 2, 31 writes)
  const updateWrites = [
    {
      update: toRestParentDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        revision: 2,
        itemCount: 30,
        createdAtIso: createdIso,
        updatedAtIso: t2Iso,
      }),
      currentDocument: { exists: true },
    },
  ];
  for (let i = 0; i < 30; i++) {
    updateWrites.push({
      update: toRestRowDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        slot: i,
        revision: 2,
        name: `Named Updated ${i + 1}`,
        category: CATEGORIES[(i + 1) % 6],
        quantity: 3,
        unitPriceMinor: 1500 + i * 10,
        updatedAtIso: t2Iso,
      }),
    });
  }
  const updateRes = await restCommit(NAMED_DB_ID, ALICE_UID, updateWrites);
  assert.equal(updateRes.status, 200, `Named DB 30-row update failed: ${updateRes.status} ${updateRes.body}`);

  // Named DB: Invalid late row at index 29 in a 30-row update MUST fail with HTTP 403 & roll back
  const badLateWrites = [
    {
      update: toRestParentDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        revision: 3,
        itemCount: 30,
        createdAtIso: createdIso,
        updatedAtIso: t3Iso,
      }),
      currentDocument: { exists: true },
    },
  ];
  for (let i = 0; i < 30; i++) {
    badLateWrites.push({
      update: toRestRowDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        slot: i,
        revision: 3,
        name: `Poison Attempt ${i}`,
        category: i === 29 ? "FORBIDDEN_CAT" : CATEGORIES[i % 6],
        quantity: 1,
        unitPriceMinor: 500,
        updatedAtIso: t3Iso,
      }),
    });
  }
  const badLateRes = await restCommit(NAMED_DB_ID, ALICE_UID, badLateWrites);
  assert.equal(badLateRes.status, 403, `Named DB bad index 29 must be 403, got ${badLateRes.status}`);

  // Verify parent remained cleanly at revision 2 on named DB
  const afterBadParent = await restGet(NAMED_DB_ID, ALICE_UID, `users/${ALICE_UID}/invoices/inv_named_30`);
  assert.equal(afterBadParent.status, 200);
  const parsedParent = JSON.parse(afterBadParent.body);
  assert.equal(parsedParent.fields.revision.integerValue, "2");

  // Named DB: Full 30-row atomic LOGICAL DELETE (rev 2 -> 3 tombstone + 30 child deletes = 31 ops)
  const deleteWrites = [
    {
      update: toRestTombstoneDoc(NAMED_DB_ID, ALICE_UID, "inv_named_30", {
        revision: 3,
        createdAtIso: createdIso,
        updatedAtIso: t3Iso,
        deletedAtIso: t3Iso,
      }),
      currentDocument: { exists: true },
    },
  ];
  for (let i = 0; i < 30; i++) {
    deleteWrites.push({
      delete: `projects/${PROJECT_ID}/databases/${NAMED_DB_ID}/documents/users/${ALICE_UID}/invoices/inv_named_30/lineItems/${i}`,
    });
  }
  const delRes = await restCommit(NAMED_DB_ID, ALICE_UID, deleteWrites);
  assert.equal(delRes.status, 200, `Named DB 30-row delete failed: ${delRes.status} ${delRes.body}`);

  const afterDelRow29 = await restGet(NAMED_DB_ID, ALICE_UID, `users/${ALICE_UID}/invoices/inv_named_30/lineItems/29`);
  assert.equal(afterDelRow29.status, 404);
});

// ============================================================================
// GATE B: Positive Full-Stack Persistence (1, 6, 30 rows; Edit, Reorder, Shrink, Grow)
// ============================================================================
test("Gate B: Positive persistence at 1, 6, and 30 rows (TRY/USD/EUR/CUSTOM), full edit, reorder, shrink 30->2, grow 2->30, and 31st/evasion slot denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const createdAt = pastDate(20000);
  const t1 = pastDate(10000);

  // 1-row TRY invoice
  const rows1 = buildModernRows("inv_1", 1, 1, { updatedAt: t1, baseUnitMinor: 4550 });
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_1", buildV2Parent({ itemCount: 1, currencyCode: "TRY", createdAt, updatedAt: t1 }), rows1)
  );
  const raw1 = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_1");
  const asm1 = assembleV2Invoice(raw1.parent, raw1.rows, ALICE_UID);
  assert.equal(asm1.ok, true, asm1.reason);
  assert.equal(asm1.invoice.totalMinor, 4550);
  assert.equal(asm1.invoice.currencyCode, "TRY");

  // 6-row USD invoice covering all 6 categories
  const rows6Usd = buildModernRows("inv_6_usd", 6, 1, { updatedAt: t1, baseUnitMinor: 1000 });
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_6_usd", buildV2Parent({ itemCount: 6, currencyCode: "USD", createdAt, updatedAt: t1 }), rows6Usd)
  );
  const raw6Usd = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_6_usd");
  const asm6Usd = assembleV2Invoice(raw6Usd.parent, raw6Usd.rows, ALICE_UID);
  assert.equal(asm6Usd.ok, true, asm6Usd.reason);
  assert.deepEqual(asm6Usd.invoice.categories, CATEGORIES);

  // 6-row EUR invoice
  const rows6Eur = buildModernRows("inv_6_eur", 6, 1, { updatedAt: t1, baseUnitMinor: 2000 });
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_6_eur", buildV2Parent({ itemCount: 6, currencyCode: "EUR", createdAt, updatedAt: t1 }), rows6Eur)
  );
  const raw6Eur = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_6_eur");
  assert.equal(assembleV2Invoice(raw6Eur.parent, raw6Eur.rows, ALICE_UID).ok, true);

  // 30-row worst-case CUSTOM currency + notes + receiptPhotoUri + all 6 categories
  const rows30Rev1 = buildModernRows("inv_30", 30, 1, { updatedAt: t1, baseUnitMinor: 1250 });
  const parent30Rev1 = buildV2Parent({
    revision: 1,
    itemCount: 30,
    currencyCode: "CUSTOM",
    customCurrencyLabel: "ر.س",
    hasReceiptPhoto: true,
    receiptPhotoUri: "content://media/picker/0/photo_30_rows.jpg",
    notes: "ملاحظة اختبارية كاملة لثلاثين منتجاً بعملة مخصصة",
    createdAt,
    updatedAt: t1,
  });
  await assertSucceeds(commitV2Create(aliceDb, ALICE_UID, "inv_30", parent30Rev1, rows30Rev1));
  const raw30Rev1 = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_30");
  const asm30Rev1 = assembleV2Invoice(raw30Rev1.parent, raw30Rev1.rows, ALICE_UID);
  assert.equal(asm30Rev1.ok, true, asm30Rev1.reason);
  assert.equal(asm30Rev1.invoice.rows.length, 30);
  assert.equal(asm30Rev1.invoice.revision, 1);
  assert.equal(asm30Rev1.invoice.currencyKey, "CUSTOM:ر.س");
  const expectedTotalRev1 = rows30Rev1.reduce((acc, r) => acc + r.quantity * r.unitPriceMinor, 0);
  assert.equal(asm30Rev1.invoice.totalMinor, expectedTotalRev1);

  // Full 30-row edit (same count 30, rev 1 -> 2): assert all values & revision replaced consistently
  const t2 = pastDate(8000);
  const rows30Rev2 = buildModernRows("inv_30", 30, 2, { updatedAt: t2, baseUnitMinor: 5000 });
  await assertSucceeds(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_30",
      { ...parent30Rev1, revision: 2, updatedAt: t2 },
      rows30Rev2
    )
  );
  const raw30Rev2 = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_30");
  const asm30Rev2 = assembleV2Invoice(raw30Rev2.parent, raw30Rev2.rows, ALICE_UID);
  assert.equal(asm30Rev2.ok, true, asm30Rev2.reason);
  assert.equal(asm30Rev2.invoice.revision, 2);
  assert.equal(asm30Rev2.invoice.rows[0].unitPriceMinor, 5000);
  assert.equal(asm30Rev2.invoice.rows[29].unitPriceMinor, 5000 + 29 * 50);

  // Reorder 30 rows (reverse order, rev 2 -> 3)
  const t3 = pastDate(6000);
  const rows30Rev3 = rows30Rev2
    .slice()
    .reverse()
    .map((r, newSlot) => ({ ...r, slot: newSlot, revision: 3, updatedAt: t3 }));
  await assertSucceeds(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_30",
      { ...parent30Rev1, revision: 3, updatedAt: t3 },
      rows30Rev3
    )
  );
  const raw30Rev3 = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_30");
  const asm30Rev3 = assembleV2Invoice(raw30Rev3.parent, raw30Rev3.rows, ALICE_UID);
  assert.equal(asm30Rev3.ok, true, asm30Rev3.reason);
  assert.equal(asm30Rev3.invoice.rows[0].name, "منتج 30");
  assert.equal(asm30Rev3.invoice.rows[29].name, "منتج 1");

  // Shrink 30 -> 2 (rev 3 -> 4; delete 28 slots in the same atomic 31-op batch)
  const t4 = pastDate(4000);
  const rows2Rev4 = buildModernRows("inv_30", 2, 4, { updatedAt: t4, baseUnitMinor: 7777 });
  const shrinkDeletes = Array.from({ length: 28 }, (_, i) => i + 2);
  await assertSucceeds(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_30",
      { ...parent30Rev1, revision: 4, itemCount: 2, updatedAt: t4 },
      rows2Rev4,
      shrinkDeletes
    )
  );
  const rawShrink = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_30");
  assert.equal(rawShrink.rows.length, 2, "Zero orphan rows may remain after shrink 30->2");
  const asmShrink = assembleV2Invoice(rawShrink.parent, rawShrink.rows, ALICE_UID);
  assert.equal(asmShrink.ok, true, asmShrink.reason);
  assert.equal(asmShrink.invoice.itemCount, 2);

  // Grow 2 -> 30 (rev 4 -> 5; rewrite slots 0..1 + create slots 2..29 in one atomic 31-op batch)
  const t5 = pastDate(2000);
  const rows30Rev5 = buildModernRows("inv_30", 30, 5, { updatedAt: t5, baseUnitMinor: 3333 });
  await assertSucceeds(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_30",
      { ...parent30Rev1, revision: 5, itemCount: 30, updatedAt: t5 },
      rows30Rev5
    )
  );
  const rawGrow = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_30");
  assert.equal(rawGrow.rows.length, 30);
  const asmGrow = assembleV2Invoice(rawGrow.parent, rawGrow.rows, ALICE_UID);
  assert.equal(asmGrow.ok, true, asmGrow.reason);
  assert.equal(asmGrow.invoice.revision, 5);

  // 31st slot & arbitrary slot ID evasion MUST fail
  for (const badSlotId of ["30", "00", "01", "extra", "item_0", "-1"]) {
    const b = aliceDb.batch();
    b.set(invoiceRef(aliceDb, ALICE_UID, "inv_30"), { ...parent30Rev1, revision: 6, itemCount: 30, updatedAt: pastDate(1000) });
    for (const r of buildModernRows("inv_30", 30, 6, { updatedAt: pastDate(1000) })) {
      b.set(rowRef(aliceDb, ALICE_UID, "inv_30", String(r.slot)), r);
    }
    b.set(
      rowRef(aliceDb, ALICE_UID, "inv_30", badSlotId),
      buildV2Row({ invoiceId: "inv_30", slot: badSlotId === "30" ? 30 : 0, revision: 6, updatedAt: pastDate(1000) })
    );
    await assertPermissionDenied(b.commit(), `evasion slotId=${badSlotId}`);
  }
});

// ============================================================================
// GATE C: Negative Validation at Indexes 0, 1, and 29 + Structural Security
// ============================================================================
test("Gate C: Negative validation at indexes 0, 1, and 29 (30-row commits), ownership/immutability, parent-only denial, and disclosed cross-doc reader rejections", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const createdAt = pastDate(12000);
  const t1 = pastDate(3000);

  async function assertBad30RowCreateDenied(caseId, badIdx, mutator) {
    const invId = `neg_${caseId}`;
    const rows = buildModernRows(invId, 30, 1, { updatedAt: t1 });
    rows[badIdx] = mutator(rows[badIdx], invId);
    const parent = buildV2Parent({ itemCount: 30, createdAt, updatedAt: t1 });
    const batch = aliceDb.batch();
    batch.set(invoiceRef(aliceDb, ALICE_UID, invId), parent);
    for (let i = 0; i < 30; i++) {
      batch.set(rowRef(aliceDb, ALICE_UID, invId, String(i)), rows[i]);
    }
    await assertPermissionDenied(batch.commit(), `${caseId} at index ${badIdx}`);
  }

  // Exercise invalid category, quantity, and price at ALL THREE required indices: 0, 1, and 29
  for (const idx of [0, 1, 29]) {
    await assertBad30RowCreateDenied(`bad_cat_idx${idx}`, idx, (r) => ({ ...r, category: "ELECTRONICS" }));
    await assertBad30RowCreateDenied(`bad_qty_idx${idx}`, idx, (r) => ({ ...r, quantity: 0 }));
    await assertBad30RowCreateDenied(`bad_price_idx${idx}`, idx, (r) => ({ ...r, unitPriceMinor: 0 }));
  }

  // Comprehensive field-specific matrix at late index 29 in full 30-row commits
  const lateMatrix = [
    ["missing_name", (r) => { const c = { ...r }; delete c.name; return c; }],
    ["missing_category", (r) => { const c = { ...r }; delete c.category; return c; }],
    ["missing_quantity", (r) => { const c = { ...r }; delete c.quantity; return c; }],
    ["missing_unitPriceMinor", (r) => { const c = { ...r }; delete c.unitPriceMinor; return c; }],
    ["missing_slot", (r) => { const c = { ...r }; delete c.slot; return c; }],
    ["missing_revision", (r) => { const c = { ...r }; delete c.revision; return c; }],
    ["missing_invoiceId", (r) => { const c = { ...r }; delete c.invoiceId; return c; }],
    ["missing_userId", (r) => { const c = { ...r }; delete c.userId; return c; }],
    ["missing_updatedAt", (r) => { const c = { ...r }; delete c.updatedAt; return c; }],
    ["unknown_key_extra", (r) => ({ ...r, extraField: "hack" })],
    ["untrusted_lineTotalMinor", (r) => ({ ...r, lineTotalMinor: 999 })],
    ["legacy_price_key", (r) => ({ ...r, price: 12.5 })],
    ["name_empty", (r) => ({ ...r, name: "" })],
    ["name_whitespace", (r) => ({ ...r, name: "   " })],
    ["name_81chars", (r) => ({ ...r, name: "أ".repeat(81) })],
    ["name_number", (r) => ({ ...r, name: 12345 })],
    ["cat_null", (r) => ({ ...r, category: null })],
    ["cat_number", (r) => ({ ...r, category: 99 })],
    ["qty_negative", (r) => ({ ...r, quantity: -2 })],
    ["qty_over_max", (r) => ({ ...r, quantity: 1_000_000 })],
    ["qty_fractional", (r) => ({ ...r, quantity: 1.5 })],
    ["qty_null", (r) => ({ ...r, quantity: null })],
    ["qty_string", (r) => ({ ...r, quantity: "2" })],
    ["unit_negative", (r) => ({ ...r, unitPriceMinor: -100 })],
    ["unit_over_max", (r) => ({ ...r, unitPriceMinor: 10_000_000_001 })],
    ["unit_fractional", (r) => ({ ...r, unitPriceMinor: 12.5 })],
    ["unit_null", (r) => ({ ...r, unitPriceMinor: null })],
    ["unit_string", (r) => ({ ...r, unitPriceMinor: "1250" })],
    ["line_total_overflow", (r) => ({ ...r, quantity: 100_000, unitPriceMinor: 200_000 })], // 20B > 10B
    ["slot_docId_mismatch", (r) => ({ ...r, slot: 28 })],
    ["wrong_invoiceId", (r) => ({ ...r, invoiceId: "other_inv" })],
    ["wrong_userId", (r) => ({ ...r, userId: BOB_UID })],
    ["revision_mismatch", (r) => ({ ...r, revision: 2 })],
  ];
  for (const [name, fn] of lateMatrix) {
    await assertBad30RowCreateDenied(name, 29, fn);
  }

  // Parent validation negative checks: itemCount 0, itemCount 31, bad currency, bad custom label, embedded array/amount
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "bad_p_count0").set(buildV2Parent({ itemCount: 0, createdAt, updatedAt: t1 })),
    "parent itemCount 0"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_p_count31", buildV2Parent({ itemCount: 31, createdAt, updatedAt: t1 }), buildModernRows("bad_p_count31", 1, 1, { updatedAt: t1 })),
    "parent itemCount 31"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_cur_gbp", buildV2Parent({ itemCount: 1, currencyCode: "GBP", createdAt, updatedAt: t1 }), buildModernRows("bad_cur_gbp", 1, 1, { updatedAt: t1 })),
    "parent invalid currency GBP"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_cur_custom_ctrl", buildV2Parent({ itemCount: 1, currencyCode: "CUSTOM", customCurrencyLabel: "A\nB", createdAt, updatedAt: t1 }), buildModernRows("bad_cur_custom_ctrl", 1, 1, { updatedAt: t1 })),
    "parent custom label control char"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_cur_try_with_label", buildV2Parent({ itemCount: 1, currencyCode: "TRY", customCurrencyLabel: "TL", createdAt, updatedAt: t1 }), buildModernRows("bad_cur_try_with_label", 1, 1, { updatedAt: t1 })),
    "TRY with customCurrencyLabel"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_receipt_flag", buildV2Parent({ itemCount: 1, hasReceiptPhoto: false, receiptPhotoUri: "https://x", createdAt, updatedAt: t1 }), buildModernRows("bad_receipt_flag", 1, 1, { updatedAt: t1 })),
    "receiptPhotoUri when hasReceiptPhoto=false"
  );
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "bad_parent_amount", { ...buildV2Parent({ itemCount: 1, createdAt, updatedAt: t1 }), amount: 100 }, buildModernRows("bad_parent_amount", 1, 1, { updatedAt: t1 })),
    "V2 parent with forbidden amount"
  );

  // Parent-only creation without children -> SERVER DENIED by boundary anchor rule!
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "parent_only_no_kids").set(buildV2Parent({ itemCount: 3, createdAt, updatedAt: t1 })),
    "parent-only create without children"
  );

  // Ghost child before parent exists -> SERVER DENIED!
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "ghost_parent", "0").set(buildV2Row({ invoiceId: "ghost_parent", slot: 0, revision: 1, updatedAt: t1 })),
    "ghost child before parent"
  );

  // Seed a valid 2-row invoice, then test: parent-only update, independent child mutation, createdAt tamper, cross-user row write
  const validParent = buildV2Parent({ itemCount: 2, createdAt, updatedAt: t1 });
  await assertSucceeds(commitV2Create(aliceDb, ALICE_UID, "inv_guard", validParent, buildModernRows("inv_guard", 2, 1, { updatedAt: t1 })));

  // Parent-only update bumping revision without updating children -> SERVER DENIED!
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "inv_guard").set({ ...validParent, revision: 2, updatedAt: pastDate(1000) }),
    "parent-only update without updating children"
  );

  // Independently altered child (same revision 1, no parent revision change) -> SERVER DENIED!
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "inv_guard", "1").set(buildV2Row({ invoiceId: "inv_guard", slot: 1, revision: 1, name: "Tampered", updatedAt: pastDate(1000) })),
    "independent child overwrite at current revision"
  );

  // Independently altered child (future revision 2, without parent update) -> SERVER DENIED!
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "inv_guard", "1").set(buildV2Row({ invoiceId: "inv_guard", slot: 1, revision: 2, name: "Tampered", updatedAt: pastDate(1000) })),
    "independent child future revision without parent"
  );

  // Active slot deletion without shrinking parent -> SERVER DENIED!
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "inv_guard", "1").delete(),
    "independent child delete"
  );

  // createdAt immutability tamper on update -> SERVER DENIED!
  await assertPermissionDenied(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_guard",
      { ...validParent, revision: 2, createdAt: pastDate(50000), updatedAt: pastDate(1000) },
      buildModernRows("inv_guard", 2, 2, { updatedAt: pastDate(1000) })
    ),
    "createdAt tamper"
  );

  // Cross-user direct child write by Bob -> SERVER DENIED!
  await assertPermissionDenied(
    rowRef(bobDb, ALICE_UID, "inv_guard", "0").set(buildV2Row({ userId: ALICE_UID, invoiceId: "inv_guard", slot: 0, revision: 1, updatedAt: pastDate(1000) })),
    "cross-user child write"
  );

  // DISCLOSED SERVER LIMITATION #1: Partial-revision malicious owner writes parent (itemCount=5) + boundary slots 0 & 4 only, omitting slots 1..3.
  // Server rules cannot check all 30 intermediate slots due to the 20-access-call batch quota; candidate reader MUST fail closed!
  const partialBatch = aliceDb.batch();
  partialBatch.set(invoiceRef(aliceDb, ALICE_UID, "malicious_partial"), buildV2Parent({ itemCount: 5, createdAt, updatedAt: t1 }));
  partialBatch.set(rowRef(aliceDb, ALICE_UID, "malicious_partial", "0"), buildV2Row({ invoiceId: "malicious_partial", slot: 0, revision: 1, updatedAt: t1 }));
  partialBatch.set(rowRef(aliceDb, ALICE_UID, "malicious_partial", "4"), buildV2Row({ invoiceId: "malicious_partial", slot: 4, revision: 1, updatedAt: t1 }));
  await assertSucceeds(partialBatch.commit());
  const rawPartial = await readV2InvoiceRaw(aliceDb, ALICE_UID, "malicious_partial");
  const asmPartial = assembleV2Invoice(rawPartial.parent, rawPartial.rows, ALICE_UID);
  assert.equal(asmPartial.ok, false, "Fail-closed reader MUST reject incomplete intermediate-slot invoice");
  assert.match(asmPartial.reason, /ROW_COUNT_MISMATCH/);

  // DISCLOSED SERVER LIMITATION #2: Cross-document aggregate sum overflow (30 valid rows of 500,000,000 minor each = 15,000,000,000 > 10,000,000,000).
  // Each individual row is valid per-row, but sum exceeds 10B minor; candidate reader MUST fail closed!
  const overflowRows = Array.from({ length: 30 }, (_, i) =>
    buildV2Row({
      invoiceId: "inv_sum_overflow",
      slot: i,
      revision: 1,
      quantity: 1,
      unitPriceMinor: 500_000_000,
      updatedAt: t1,
    })
  );
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_sum_overflow", buildV2Parent({ itemCount: 30, createdAt, updatedAt: t1 }), overflowRows)
  );
  const rawOverflow = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_sum_overflow");
  const asmOverflow = assembleV2Invoice(rawOverflow.parent, rawOverflow.rows, ALICE_UID);
  assert.equal(asmOverflow.ok, false, "Fail-closed reader MUST reject cross-doc aggregate sum > 10B minor");
  assert.equal(asmOverflow.reason, "INVOICE_AGGREGATE_OVERFLOW");
});

// ============================================================================
// GATE D: Atomic Rollback, Concurrency, Arrival-Order & Currency-Isolated Projection
// ============================================================================
test("Gate D: Atomic rollback on invalid 30-row create/update, competing same-revision conflict rejection, arrival-order safety, and currency-isolated exact totals", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const createdAt = pastDate(15000);
  const t1 = pastDate(8000);

  // 1. Failed 30-row CREATE leaves zero parent and zero children
  const badNewRows = buildModernRows("inv_atomic_new", 30, 1, { updatedAt: t1 });
  badNewRows[29].quantity = -5;
  await assertPermissionDenied(
    commitV2Create(aliceDb, ALICE_UID, "inv_atomic_new", buildV2Parent({ itemCount: 30, createdAt, updatedAt: t1 }), badNewRows),
    "invalid new 30-row create"
  );
  const afterBadNew = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_atomic_new");
  assert.equal(afterBadNew.parent.exists, false);
  assert.equal(afterBadNew.rows.length, 0);

  // 2. Valid 30-row snapshot followed by poisoned 31-op update -> bit-for-bit rollback
  const validRows = buildModernRows("inv_atomic_upd", 30, 1, { updatedAt: t1, baseUnitMinor: 1111 });
  const validParent = buildV2Parent({ itemCount: 30, currencyCode: "TRY", createdAt, updatedAt: t1 });
  await assertSucceeds(commitV2Create(aliceDb, ALICE_UID, "inv_atomic_upd", validParent, validRows));
  const beforeSnap = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_atomic_upd");

  const t2 = pastDate(4000);
  const badUpdRows = buildModernRows("inv_atomic_upd", 30, 2, { updatedAt: t2, baseUnitMinor: 9999 });
  badUpdRows[29].unitPriceMinor = 0; // invalid at last row
  await assertPermissionDenied(
    commitV2Update(aliceDb, ALICE_UID, "inv_atomic_upd", { ...validParent, revision: 2, updatedAt: t2 }, badUpdRows),
    "poisoned 30-row update"
  );
  const afterSnap = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_atomic_upd");
  assert.deepEqual(afterSnap, beforeSnap, "Rejected 31-op update must leave parent & all 30 children bit-for-bit unchanged");

  // 3. Competing two edits based on the SAME base revision (rev 1 -> 2): at most one succeeds!
  const tA = pastDate(3000);
  const tB = pastDate(2500);
  const rowsA = buildModernRows("inv_atomic_upd", 30, 2, { updatedAt: tA, baseUnitMinor: 2000 });
  const rowsB = buildModernRows("inv_atomic_upd", 30, 2, { updatedAt: tB, baseUnitMinor: 3000 });
  await assertSucceeds(
    commitV2Update(aliceDb, ALICE_UID, "inv_atomic_upd", { ...validParent, revision: 2, updatedAt: tA }, rowsA)
  );
  // Second client still attempting revision 2 (stale base rev 1) -> DENIED because existing.revision is now 2 != 1!
  await assertPermissionDenied(
    commitV2Update(aliceDb, ALICE_UID, "inv_atomic_upd", { ...validParent, revision: 2, updatedAt: tB }, rowsB),
    "competing stale same-base revision 2 commit"
  );
  const afterCompete = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_atomic_upd");
  const asmCompete = assembleV2Invoice(afterCompete.parent, afterCompete.rows, ALICE_UID);
  assert.equal(asmCompete.ok, true);
  assert.equal(asmCompete.invoice.revision, 2);
  assert.equal(asmCompete.invoice.rows[0].unitPriceMinor, 2000);

  // 4. Snapshot arrival-order resilience in pure assembler (parent/children arriving out of sync)
  // 4a. Parent rev 2 arrives while rows are still rev 1
  const outOfOrderA = assembleV2Invoice(afterCompete.parent, beforeSnap.rows, ALICE_UID);
  assert.equal(outOfOrderA.ok, false);
  assert.match(outOfOrderA.reason, /REVISION_MISMATCH/);

  // 4b. Mixed revision rows (slots 0..14 rev 2, slots 15..29 rev 1)
  const mixedRows = [...afterCompete.rows.slice(0, 15), ...beforeSnap.rows.slice(15)];
  const outOfOrderB = assembleV2Invoice(afterCompete.parent, mixedRows, ALICE_UID);
  assert.equal(outOfOrderB.ok, false);
  assert.match(outOfOrderB.reason, /REVISION_MISMATCH/);

  // 4c. Duplicate slot
  const dupRows = [afterCompete.rows[0], ...afterCompete.rows.slice(0, 29)];
  const outOfOrderC = assembleV2Invoice(afterCompete.parent, dupRows, ALICE_UID);
  assert.equal(outOfOrderC.ok, false);
  assert.match(outOfOrderC.reason, /DUPLICATE_SLOT/);

  // 5. Exact integer minor-unit totals, category totals, and strict currency isolation
  await assertSucceeds(
    commitV2Create(
      aliceDb,
      ALICE_UID,
      "inv_try_a",
      buildV2Parent({ itemCount: 2, currencyCode: "TRY", createdAt, updatedAt: t1 }),
      [
        buildV2Row({ invoiceId: "inv_try_a", slot: 0, revision: 1, name: "حليب", category: "GROCERIES", quantity: 3, unitPriceMinor: 1235, updatedAt: t1 }), // 3705
        buildV2Row({ invoiceId: "inv_try_a", slot: 1, revision: 1, name: "صابون", category: "CLEANING", quantity: 2, unitPriceMinor: 499, updatedAt: t1 }), // 998
      ]
    )
  );
  await assertSucceeds(
    commitV2Create(
      aliceDb,
      ALICE_UID,
      "inv_usd_a",
      buildV2Parent({ itemCount: 1, currencyCode: "USD", createdAt, updatedAt: t1 }),
      [buildV2Row({ invoiceId: "inv_usd_a", slot: 0, revision: 1, name: "Flight", category: "TRANSPORT", quantity: 1, unitPriceMinor: 25000, updatedAt: t1 })]
    )
  );
  await assertSucceeds(
    commitV2Create(
      aliceDb,
      ALICE_UID,
      "inv_custom_sar",
      buildV2Parent({ itemCount: 1, currencyCode: "CUSTOM", customCurrencyLabel: "SAR", createdAt, updatedAt: t1 }),
      [buildV2Row({ invoiceId: "inv_custom_sar", slot: 0, revision: 1, name: "Coffee", category: "GROCERIES", quantity: 4, unitPriceMinor: 1850, updatedAt: t1 })] // 7400
    )
  );

  const assembledList = [];
  for (const id of ["inv_try_a", "inv_usd_a", "inv_custom_sar"]) {
    const raw = await readV2InvoiceRaw(aliceDb, ALICE_UID, id);
    const res = assembleV2Invoice(raw.parent, raw.rows, ALICE_UID);
    assert.equal(res.ok, true, res.reason);
    assembledList.push(res.invoice);
  }
  const proj = projectCurrencyIsolatedAnalytics(assembledList);
  assert.deepEqual(Object.keys(proj).sort(), ["CUSTOM:SAR", "TRY", "USD"]);
  assert.equal(proj["TRY"].totalMinor, 4703);
  assert.equal(proj["TRY"].categoriesMinor["GROCERIES"], 3705);
  assert.equal(proj["TRY"].categoriesMinor["CLEANING"], 998);
  assert.equal(proj["USD"].totalMinor, 25000);
  assert.equal(proj["CUSTOM:SAR"].totalMinor, 7400);
});

// ============================================================================
// GATE E: Logical Deletion Tombstone, Rollback, Anti-Resurrection & Residual Cleanup
// ============================================================================
test("Gate E: Atomic 30-row logical delete, financial metadata stripping, anti-resurrection, non-owner denial, rollback, and partial-tombstone residual cleanup", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const createdAt = pastDate(20000);
  const t1 = pastDate(10000);

  // Create target 30-row invoice + an unrelated control invoice to ensure strict isolation
  const pTarget = buildV2Parent({
    itemCount: 30,
    currencyCode: "CUSTOM",
    customCurrencyLabel: "TL",
    hasReceiptPhoto: true,
    receiptPhotoUri: "https://example.com/secret_receipt.jpg",
    notes: "Sensitive financial note",
    createdAt,
    updatedAt: t1,
  });
  await assertSucceeds(commitV2Create(aliceDb, ALICE_UID, "inv_del_30", pTarget, buildModernRows("inv_del_30", 30, 1, { updatedAt: t1 })));
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_control", buildV2Parent({ itemCount: 1, createdAt, updatedAt: t1 }), buildModernRows("inv_control", 1, 1, { updatedAt: t1 }))
  );

  // 1. Direct physical parent delete on V2 is SERVER DENIED (no orphan children allowed)
  await assertPermissionDenied(invoiceRef(aliceDb, ALICE_UID, "inv_del_30").delete(), "physical V2 parent delete");

  // 2. Direct parent-only tombstone without deleting slot 0 is SERVER DENIED
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "inv_del_30").set(buildV2Tombstone({ revision: 2, createdAt, updatedAt: pastDate(5000), deletedAt: pastDate(5000) })),
    "parent-only tombstone without deleting slot 0"
  );

  // 3. Non-owner (Bob) cannot delete Alice's invoice or rows
  await assertPermissionDenied(
    commitV2LogicalDelete(
      bobDb,
      ALICE_UID,
      "inv_del_30",
      buildV2Tombstone({ userId: ALICE_UID, revision: 2, createdAt, updatedAt: pastDate(5000), deletedAt: pastDate(5000) }),
      Array.from({ length: 30 }, (_, i) => i)
    ),
    "Bob cross-user logical delete"
  );

  // 4. Invalid deletion batch (wrong revision 99 + 30 child deletes) -> whole batch rolls back, all 30 rows survive!
  const beforeBadDel = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_del_30");
  await assertPermissionDenied(
    commitV2LogicalDelete(
      aliceDb,
      ALICE_UID,
      "inv_del_30",
      buildV2Tombstone({ revision: 99, createdAt, updatedAt: pastDate(4000), deletedAt: pastDate(4000) }),
      Array.from({ length: 30 }, (_, i) => i)
    ),
    "invalid deletion batch revision 99"
  );
  const afterBadDel = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_del_30");
  assert.deepEqual(afterBadDel, beforeBadDel, "Failed deletion batch must leave 30-row snapshot intact");

  // 5. Normal atomic 30-row logical delete (1 tombstone + 30 row deletes = 31 ops) -> SUCCEEDS!
  const tDel = pastDate(3000);
  await assertSucceeds(
    commitV2LogicalDelete(
      aliceDb,
      ALICE_UID,
      "inv_del_30",
      buildV2Tombstone({ revision: 2, createdAt, updatedAt: tDel, deletedAt: tDel }),
      Array.from({ length: 30 }, (_, i) => i)
    )
  );
  const afterDel = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_del_30");
  assert.equal(afterDel.parent.exists, true);
  assert.equal(afterDel.parent.data.state, "DELETED");
  assert.equal(afterDel.parent.data.itemCount, 0);
  assert.equal(afterDel.rows.length, 0, "Normal 30-row logical delete must leave zero row docs");

  // Verify financial/receipt/note metadata was stripped from tombstone
  assert.deepEqual(
    Object.keys(afterDel.parent.data).sort(),
    ["createdAt", "deletedAt", "itemCount", "revision", "schemaVersion", "state", "updatedAt", "userId"]
  );

  // Assembler excludes DELETED tombstone
  const asmDel = assembleV2Invoice(afterDel.parent, afterDel.rows, ALICE_UID);
  assert.equal(asmDel.ok, false);
  assert.equal(asmDel.reason, "TOMBSTONE_DELETED");

  // 6. Post-delete anti-resurrection & stale row write denials
  await assertPermissionDenied(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "inv_del_30",
      buildV2Parent({ revision: 3, itemCount: 1, createdAt, updatedAt: pastDate(1000) }),
      buildModernRows("inv_del_30", 1, 3, { updatedAt: pastDate(1000) })
    ),
    "parent resurrection DELETED -> ACTIVE"
  );
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "inv_del_30", "0").set(buildV2Row({ invoiceId: "inv_del_30", slot: 0, revision: 2, updatedAt: pastDate(1000) })),
    "child recreation after tombstone"
  );
  await assertPermissionDenied(invoiceRef(aliceDb, ALICE_UID, "inv_del_30").delete(), "physical delete of V2 tombstone");

  // Unrelated control invoice is completely unaffected
  const controlRaw = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_control");
  assert.equal(assembleV2Invoice(controlRaw.parent, controlRaw.rows, ALICE_UID).ok, true);

  // 7. Malicious partial tombstone (deletes slot 0 only, leaving residual slots 1..2):
  //    Verify normal active reads/analytics cannot surface residuals, new row creation fails, and idempotent cleanup removes residuals!
  await assertSucceeds(
    commitV2Create(aliceDb, ALICE_UID, "inv_partial_del", buildV2Parent({ itemCount: 3, createdAt, updatedAt: t1 }), buildModernRows("inv_partial_del", 3, 1, { updatedAt: t1 }))
  );
  await assertSucceeds(
    commitV2LogicalDelete(aliceDb, ALICE_UID, "inv_partial_del", buildV2Tombstone({ revision: 2, createdAt, updatedAt: tDel, deletedAt: tDel }), [0])
  );
  // Active query does NOT surface tombstoned parent
  const activeSnap = await aliceDb.collection("users").doc(ALICE_UID).collection("invoices").where("state", "==", "ACTIVE").get();
  assert.equal(activeSnap.docs.some((d) => d.id === "inv_partial_del"), false);
  // Assembler rejects even if raw docs are inspected
  const rawResid = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_partial_del");
  assert.equal(rawResid.rows.length, 2, "Residual slots 1..2 exist after malicious partial tombstone");
  assert.equal(assembleV2Invoice(rawResid.parent, rawResid.rows, ALICE_UID).ok, false);
  // Creating a new row on tombstoned parent FAILS
  await assertPermissionDenied(
    rowRef(aliceDb, ALICE_UID, "inv_partial_del", "0").set(buildV2Row({ invoiceId: "inv_partial_del", slot: 0, revision: 2, updatedAt: pastDate(1000) })),
    "new row creation on partial-tombstoned parent"
  );
  // Idempotent residual cleanup delete SUCCEEDS and leaves 0 residual rows
  const cleanupBatch = aliceDb.batch();
  cleanupBatch.delete(rowRef(aliceDb, ALICE_UID, "inv_partial_del", "1"));
  cleanupBatch.delete(rowRef(aliceDb, ALICE_UID, "inv_partial_del", "2"));
  await assertSucceeds(cleanupBatch.commit());
  const afterCleanup = await readV2InvoiceRaw(aliceDb, ALICE_UID, "inv_partial_del");
  assert.equal(afterCleanup.rows.length, 0);
});

// ============================================================================
// GATE F: Baseline Security Regressions & Legacy V1 Coexistence / Cutover
// ============================================================================
test("Gate F: Baseline security regressions (default-deny, profile, incomes) and legacy V1 coexistence (owner read OK, new legacy blocked, no dual/downgrade, atomic V1->V2 upgrade OK)", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const createdAt = pastDate(15000);
  const updatedAt = pastDate(3000);

  // 1. Default-deny on unknown collection & unauthenticated denial
  await assertPermissionDenied(aliceDb.collection("unknown_col").doc("x").get(), "unknown collection get");
  await assertPermissionDenied(unauthDb.collection("users").doc(ALICE_UID).get(), "unauth profile get");
  await assertPermissionDenied(aliceDb.collection("users").get(), "users collection list denied");

  // 2. UserProfile owner CRUD, ghost field denial, cross-user denial
  const profileRef = aliceDb.collection("users").doc(ALICE_UID);
  await assertSucceeds(
    profileRef.set({
      userId: ALICE_UID,
      selectedPeriod: "MONTHLY",
      seededDefaults: false,
      createdAt,
      updatedAt,
    })
  );
  await assertSucceeds(profileRef.update({ selectedPeriod: "WEEKLY", updatedAt: pastDate(1000) }));
  await assertPermissionDenied(profileRef.update({ ghost: true, updatedAt: pastDate(500) }), "profile ghost field");
  await assertPermissionDenied(bobDb.collection("users").doc(ALICE_UID).get(), "cross-user profile read");

  // 3. IncomeRecord owner CRUD, list query, periodType validation, cross-user isolation
  const incRef = aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_1");
  await assertSucceeds(
    incRef.set({
      userId: ALICE_UID,
      amount: 15000,
      periodType: "MONTHLY",
      cycleLabel: "ديسمبر",
      cycleStartLabel: "1 ديسمبر",
      recordedAtMs: 1733000000000,
      createdAt,
      updatedAt,
    })
  );
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("incomes").orderBy("recordedAtMs").get());
  await assertPermissionDenied(
    aliceDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_bad").set({
      userId: ALICE_UID,
      amount: 1000,
      periodType: "YEARLY",
      cycleLabel: "2026",
      cycleStartLabel: "1 Jan",
      recordedAtMs: 1733000000000,
      createdAt,
      updatedAt,
    }),
    "income invalid periodType"
  );
  await assertPermissionDenied(bobDb.collection("users").doc(ALICE_UID).collection("incomes").doc("inc_1").get(), "cross-user income read");

  // 4. Legacy V1 embedded invoice coexistence (seeded via admin bypass ONLY as synthetic existing data)
  const legacyDoc = {
    userId: ALICE_UID,
    title: "فاتورة قديمة",
    amount: 120.5,
    categories: ["GROCERIES", "CLEANING"],
    hasReceiptPhoto: false,
    invoiceDateMs: 1730000000000,
    currencyCode: "TRY",
    lineItems: [
      { name: "خبز", price: 20.5, category: "GROCERIES" }, // legacy omitted quantity & unitPrice
      { name: "منظف", price: 100.0, category: "CLEANING", quantity: 1, unitPrice: null },
    ],
    createdAt,
    updatedAt,
  };
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("users").doc(ALICE_UID).collection("invoices").doc("legacy_v1").set(legacyDoc);
  });

  // Owner can read & list seeded legacy V1; Bob denied
  const ownerLegacySnap = await assertSucceeds(invoiceRef(aliceDb, ALICE_UID, "legacy_v1").get());
  assert.equal(ownerLegacySnap.exists, true);
  assert.equal(ownerLegacySnap.data().amount, 120.5);
  await assertPermissionDenied(invoiceRef(bobDb, ALICE_UID, "legacy_v1").get(), "cross-user legacy V1 read");

  // New legacy V1 embedded create is DENIED (no bypass back to unvalidated embedded array)
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "new_legacy_blocked").set(legacyDoc),
    "new legacy V1 embedded create"
  );

  // Updating seeded legacy V1 in V1 shape is DENIED
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "legacy_v1").update({ amount: 999.0, updatedAt: pastDate(1000) }),
    "legacy V1 -> V1 embedded update"
  );

  // Mixed dual V1+V2 representation is DENIED
  await assertPermissionDenied(
    commitV2Create(
      aliceDb,
      ALICE_UID,
      "dual_v1_v2",
      { ...buildV2Parent({ itemCount: 1, createdAt, updatedAt }), lineItems: legacyDoc.lineItems },
      buildModernRows("dual_v1_v2", 1, 1, { updatedAt })
    ),
    "mixed dual V1+V2 create"
  );

  // Explicit atomic on-demand V1 -> V2 conversion SUCCEEDS and strips legacy embedded fields
  const upgradeTime = pastDate(1000);
  await assertSucceeds(
    commitV2Update(
      aliceDb,
      ALICE_UID,
      "legacy_v1",
      buildV2Parent({ itemCount: 2, revision: 1, currencyCode: "TRY", createdAt, updatedAt: upgradeTime }),
      [
        buildV2Row({ invoiceId: "legacy_v1", slot: 0, revision: 1, name: "خبز", category: "GROCERIES", quantity: 1, unitPriceMinor: 2050, updatedAt: upgradeTime }),
        buildV2Row({ invoiceId: "legacy_v1", slot: 1, revision: 1, name: "منظف", category: "CLEANING", quantity: 1, unitPriceMinor: 10000, updatedAt: upgradeTime }),
      ]
    )
  );
  const upgradedRaw = await readV2InvoiceRaw(aliceDb, ALICE_UID, "legacy_v1");
  assert.equal("lineItems" in upgradedRaw.parent.data, false);
  assert.equal("amount" in upgradedRaw.parent.data, false);
  const upgradedAsm = assembleV2Invoice(upgradedRaw.parent, upgradedRaw.rows, ALICE_UID);
  assert.equal(upgradedAsm.ok, true, upgradedAsm.reason);
  assert.equal(upgradedAsm.invoice.totalMinor, 12050);

  // Downgrade V2 -> V1 is DENIED
  await assertPermissionDenied(
    invoiceRef(aliceDb, ALICE_UID, "legacy_v1").set(legacyDoc),
    "V2 -> V1 downgrade"
  );
});

// ============================================================================
// GATE G: Measured Resource Accounting (1, 6, 30 rows)
// ============================================================================
test("Gate G: Measured client document operation counts for 1, 6, and 30 rows (create, full edit, shrink, grow, delete)", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const createdAt = pastDate(20000);
  const t1 = pastDate(8000);
  const t2 = pastDate(4000);
  const t3 = pastDate(2000);

  const metrics = [];
  for (const n of [1, 6, 30]) {
    const invId = `acct_${n}`;
    const p1 = buildV2Parent({ itemCount: n, revision: 1, createdAt, updatedAt: t1 });
    const createOps = await commitV2Create(aliceDb, ALICE_UID, invId, p1, buildModernRows(invId, n, 1, { updatedAt: t1 }));
    const rawAfterCreate = await readV2InvoiceRaw(aliceDb, ALICE_UID, invId);
    const readDocs = 1 + rawAfterCreate.rows.length;
    const editOps = await commitV2Update(
      aliceDb,
      ALICE_UID,
      invId,
      { ...p1, revision: 2, updatedAt: t2 },
      buildModernRows(invId, n, 2, { updatedAt: t2 })
    );
    const delOps = await commitV2LogicalDelete(
      aliceDb,
      ALICE_UID,
      invId,
      buildV2Tombstone({ revision: 3, createdAt, updatedAt: t3, deletedAt: t3 }),
      Array.from({ length: n }, (_, i) => i)
    );
    assert.equal(createOps.writes, n + 1);
    assert.equal(readDocs, n + 1);
    assert.equal(editOps.writes, n + 1);
    assert.equal(delOps.writes, 1);
    assert.equal(delOps.deletes, n);
    metrics.push({
      rows: n,
      createWrites: createOps.writes,
      readDocs,
      fullEditWrites: editOps.writes,
      deleteWrites: delOps.writes,
      deleteDeletes: delOps.deletes,
    });
  }
  console.log("H3A_MEASURED_METRICS=" + JSON.stringify(metrics));
});
