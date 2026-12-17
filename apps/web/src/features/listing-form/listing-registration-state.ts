import { readRegistration, sameReceipt, type RegistrationReceipt } from "./registration-receipt";

type View = Readonly<{
  phase: "EDITING" | "SENDING" | "UNKNOWN" | "PENDING" | "CREATED" | "REJECTED" | "CONFLICT";
  notice?: "NOT_FOUND" | "UNAVAILABLE" | "INVALID_AMOUNT" | "INVALID_INPUT" | "STORAGE" | "PROFILE_REQUIRED" | "ACCOUNT_INACTIVE";
  auctionId?: string;
  reason?: string;
}>;

type Attempt = Readonly<{
  key: string;
  body?: string;
  uncertain?: boolean;
  restored?: boolean;
  reentered?: boolean;
  receipt?: Extract<RegistrationReceipt, { state: "PENDING" }>;
}>;

type ActiveRegistration = Readonly<{ view: View; attempt: Attempt }>;
export type RegistrationState = Readonly<{ view: View; attempt?: Attempt }>;
export type RegistrationMethod = "POST" | "GET";
export type RegistrationResponse = Readonly<{ status: number; body: unknown }>;

export function initialRegistration(key?: string, storageBlocked = false): RegistrationState {
  return key
    ? { view: { phase: "UNKNOWN" }, attempt: { key, uncertain: true, restored: true } }
    : { view: { phase: "EDITING", notice: storageBlocked ? "STORAGE" : undefined } };
}

export function registrationActions({ view: { phase, notice }, attempt }: RegistrationState) {
  const canEdit = phase === "EDITING";
  const submitting = phase === "SENDING";
  const continuing = canEdit && Boolean(attempt?.reentered);
  return {
    canEdit,
    submitting,
    continuing,
    showSubmit: canEdit || submitting,
    canSubmit: canEdit && notice !== "STORAGE" && (!attempt || (continuing && !attempt.body)),
    canCheck: phase === "UNKNOWN" || phase === "PENDING" || phase === "CONFLICT",
    canRetry: phase === "UNKNOWN" && Boolean(attempt?.body),
    canResume: phase === "UNKNOWN" && notice === "NOT_FOUND" && Boolean(attempt) && !attempt?.body,
    canReset: phase === "CREATED" || phase === "REJECTED",
  };
}

export function stageRegistration(state: RegistrationState, key: string, body: string | undefined): RegistrationState {
  return { view: state.view, attempt: { ...state.attempt, key, body } };
}

export function resumeRegistration(state: RegistrationState): RegistrationState {
  if (!state.attempt || !registrationActions(state).canResume) return state;
  return { view: { phase: "EDITING" }, attempt: { ...state.attempt, reentered: true } };
}

export function beginRegistrationRequest(state: RegistrationState, method: RegistrationMethod): ActiveRegistration | undefined {
  const { attempt } = state;
  if (!attempt) return;
  const { canEdit, canCheck, canRetry } = registrationActions(state);
  if (method === "GET" ? !canCheck : !attempt.body || !(canEdit || canRetry)) return;
  return {
    view: method === "POST" ? { phase: "SENDING" } : state.view,
    attempt: attempt.restored ? { ...attempt, restored: false } : attempt,
  };
}

function unresolved({ view, attempt }: ActiveRegistration, notice: NonNullable<View["notice"]>): RegistrationState {
  const phase = view.phase === "PENDING" || view.phase === "CONFLICT" ? view.phase : "UNKNOWN";
  return { view: { phase, notice }, attempt: { ...attempt, uncertain: true } };
}

export function registrationStorageFailed(state: RegistrationState): RegistrationState {
  return state.view.phase === "EDITING" ? { ...state, view: { phase: "EDITING", notice: "STORAGE" } } : state;
}

export function receiveRegistration(
  state: ActiveRegistration, method: RegistrationMethod, response?: RegistrationResponse,
): Readonly<{ state: RegistrationState; clearStoredKey?: true }> {
  if (!response) return { state: unresolved(state, "UNAVAILABLE") };
  const { status, body } = response;
  const { attempt } = state;
  const key = { key: attempt.key };
  const result = readRegistration(status, body, method === "POST");
  if (result?.kind === "LEGACY") {
    return { state: { view: { phase: "CREATED", auctionId: result.auctionId }, attempt: key }, clearStoredKey: true };
  }
  if (result?.kind === "CATALOG" && sameReceipt(attempt.receipt, result.receipt)) {
    const receipt = result.receipt;
    switch (receipt.state) {
      case "PENDING": return { state: { view: { phase: "PENDING" }, attempt: { ...key, receipt } } };
      case "CREATED": return { state: { view: { phase: "CREATED", auctionId: receipt.auctionId }, attempt: key } };
      case "REJECTED": return { state: { view: { phase: "REJECTED", reason: receipt.reasonCode }, attempt: key } };
    }
  }

  const code = typeof body === "object" && body !== null && "code" in body ? body.code : undefined;
  if (method === "POST" && status === 409 && code === "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH") {
    return { state: { view: { phase: "CONFLICT" }, attempt: key } };
  }
  if (method === "POST" && status === 403 && (code === "PROFILE_REQUIRED" || code === "ACCOUNT_INACTIVE")) {
    if (attempt.uncertain) return { state: unresolved(state, code) };
    return { state: { view: { phase: "EDITING", notice: code } }, clearStoredKey: true };
  }
  if (method === "POST" && (!attempt.uncertain || attempt.reentered)
    && ((status === 400 && (code === "INVALID_WON_AMOUNT" || code === "INVALID_CATALOG_REQUEST"))
      || (status === 409 && code === "UPLOAD_NOT_READY"))) {
    const view: View = { phase: "EDITING", notice: code === "INVALID_WON_AMOUNT" ? "INVALID_AMOUNT" : "INVALID_INPUT" };
    return attempt.reentered
      ? { state: { view, attempt: { ...attempt, body: undefined } } }
      : { state: { view }, clearStoredKey: true };
  }

  return { state: unresolved(state, method === "GET" && status === 404 ? "NOT_FOUND" : "UNAVAILABLE") };
}
