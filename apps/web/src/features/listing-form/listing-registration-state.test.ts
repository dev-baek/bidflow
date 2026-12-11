import { expect, it } from "vitest";
import {
  beginRegistrationRequest, initialRegistration, receiveRegistration, registrationActions, stageRegistration,
  type RegistrationMethod, type RegistrationResponse, type RegistrationState,
} from "./listing-registration-state";

const key = "12345678-1234-4234-8234-123456789abc";
const product = "3794271f-32b5-437a-b0d4-9e30072e76ec";
const pending = { registrationId: key, productId: product, state: "PENDING" } as const;
const payload = '{"title":"camera"}';

function respond(state: RegistrationState, method: RegistrationMethod, response?: RegistrationResponse) {
  const sent = beginRegistrationRequest(state, method);
  if (!sent) throw new Error(`${method} is not allowed from ${state.view.phase}`);
  return receiveRegistration(sent, method, response);
}

it("only discards a new key for a definitive validation failure before any ambiguous response", () => {
  const staged = stageRegistration(initialRegistration(), key, payload);
  const rejection = { status: 400, body: { code: "INVALID_WON_AMOUNT" } };
  const first = respond(staged, "POST", rejection);
  expect(first).toEqual({ state: { view: { phase: "EDITING", notice: "INVALID_AMOUNT" } }, clearStoredKey: true });

  const lost = respond(staged, "POST").state;
  const retried = respond(lost, "POST", rejection);
  expect(retried.state.view).toEqual({ phase: "UNKNOWN", notice: "UNAVAILABLE" });
  expect(retried.clearStoredKey).toBeUndefined();
  expect(registrationActions(retried.state)).toMatchObject({
    canEdit: false, canCheck: true, canRetry: true, canResume: false, canReset: false,
  });
  expect(beginRegistrationRequest(retried.state, "POST")?.attempt).toMatchObject({ key, body: payload });
});

it("keeps the original receipt authoritative until it reaches a final state", () => {
  const accepted = respond(initialRegistration(key), "GET", { status: 200, body: pending }).state;
  const created = { ...pending, state: "CREATED", auctionId: key };
  const foreign = respond(accepted, "GET", { status: 200, body: { ...created, productId: key } }).state;
  expect(foreign.view).toEqual({ phase: "PENDING", notice: "UNAVAILABLE" });
  expect(registrationActions(foreign)).toMatchObject({ canCheck: true, canRetry: false, canResume: false });

  const settled = respond(foreign, "GET", { status: 200, body: created });
  expect(settled.state.view).toEqual({ phase: "CREATED", auctionId: key });
  expect(settled.clearStoredKey).toBeUndefined();
  expect(registrationActions(settled.state)).toMatchObject({ canCheck: false, canReset: true });
  expect(beginRegistrationRequest(settled.state, "GET")).toBeUndefined();
});

it("allows only status lookups after a body mismatch, even if the next lookup is missing", () => {
  const staged = stageRegistration(initialRegistration(), key, payload);
  const mismatch = respond(staged, "POST", { status: 409, body: { code: "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH" } }).state;
  const missing = respond(mismatch, "GET", { status: 404, body: null }).state;
  expect(missing.view).toEqual({ phase: "CONFLICT", notice: "NOT_FOUND" });
  expect(registrationActions(missing)).toMatchObject({ canCheck: true, canRetry: false, canResume: false, canSubmit: false });
  expect(beginRegistrationRequest(missing, "POST")).toBeUndefined();
});
