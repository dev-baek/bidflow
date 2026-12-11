import { useCallback, useEffect, useRef, useState } from "react";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { cognitoReceiptScope, isRegistrationKey, readRegistration, registrationSlot, sameReceipt, type RegistrationReceipt } from "./registration-receipt";

type View = {
  phase: "EDITING" | "SENDING" | "UNKNOWN" | "PENDING" | "CREATED" | "REJECTED" | "CONFLICT";
  notice?: "NOT_FOUND" | "UNAVAILABLE" | "INVALID_AMOUNT" | "INVALID_INPUT" | "STORAGE";
  auctionId?: string;
  reason?: string;
};
type Attempt = {
  key: string;
  body?: string;
  uncertain?: boolean;
  conflict?: boolean;
  restored?: boolean;
  reentered?: boolean;
  final?: boolean;
  receipt?: RegistrationReceipt;
};

function restore(api: string, seller?: string, issuer?: string) {
  if (!seller) return {};
  try {
    const slot = registrationSlot(api, seller, issuer);
    const key = sessionStorage.getItem(slot);
    if (key !== null && !isRegistrationKey(key)) return { blocked: true };
    return { slot, attempt: key ? { key, uncertain: true, restored: true } : undefined };
  } catch { return { blocked: true }; }
}

export function useListingRegistration(api: string, seller?: string, access?: AccessTokenSource) {
  const [initial] = useState(() => {
    if (!access) return restore(api, seller);
    const owner = cognitoReceiptScope(access.token());
    return owner ? restore(api, owner.seller, owner.issuer) : { blocked: true };
  });
  const attempt = useRef<Attempt | undefined>(initial.attempt);
  const active = useRef<AbortController | null>(null);
  const [view, setView] = useState<View>(initial.attempt ? { phase: "UNKNOWN" }
    : { phase: "EDITING", notice: initial.blocked ? "STORAGE" : undefined });
  const [delayed, setDelayed] = useState(false);
  const [checking, setChecking] = useState(false);
  const checkingStatus = view.phase === "UNKNOWN" || view.phase === "PENDING" || view.phase === "CONFLICT";

  useEffect(() => () => { active.current?.abort(); active.current = null; }, []);

  const forget = useCallback(() => {
    try {
      if (initial.slot) sessionStorage.removeItem(initial.slot);
      return !initial.blocked;
    } catch { return false; }
  }, [initial]);

  const run = useCallback(async (method: "POST" | "GET") => {
    const current = attempt.current;
    if (!current || current.final || active.current || (!seller && !access)
      || (method === "POST" && (!current.body || current.conflict || current.receipt))) return;
    current.restored = false;
    const abort = new AbortController();
    active.current = abort;
    const timeout = window.setTimeout(() => abort.abort(), 8_000);
    const stillCurrent = () => active.current === abort && attempt.current === current;
    const unresolved = (notice: View["notice"]) => {
      current.uncertain = true;
      setView({ phase: current.receipt ? "PENDING" : current.conflict ? "CONFLICT" : "UNKNOWN", notice });
    };
    if (method === "GET") setChecking(true);
    else setView({ phase: "SENDING" });
    try {
      const request = access ? protectApiRequest(api, fetch, access) : fetch;
      const response = await request(joinApiUrl(api, method === "POST" ? "/api/v1/listings" : "/api/v1/me/listing-registration"), {
        method, signal: abort.signal, redirect: "error", cache: "no-store",
        headers: {
          Accept: "application/json", "Idempotency-Key": current.key,
          ...(!access && seller ? { "X-Actor-Id": seller } : {}),
          ...(method === "POST" ? { "Content-Type": "application/json" } : {}),
        },
        body: method === "POST" ? current.body : undefined,
      });
      const body: unknown = await response.json().catch(() => undefined);
      if (!stillCurrent()) return;
      if (abort.signal.aborted) { unresolved("UNAVAILABLE"); return; }
      const code = typeof body === "object" && body !== null && "code" in body ? body.code : undefined;
      const result = readRegistration(response.status, body, method === "POST");
      if (result?.kind === "LEGACY") {
        current.final = true;
        current.body = undefined;
        forget();
        setView({ phase: "CREATED", auctionId: result.auctionId });
      } else if (result?.kind === "CATALOG" && sameReceipt(current.receipt, result.receipt)) {
        const data = result.receipt;
        current.receipt = data;
        current.final = data.state !== "PENDING";
        current.body = undefined;
        setView(data.state === "CREATED" ? { phase: "CREATED", auctionId: data.auctionId }
          : data.state === "REJECTED" ? { phase: "REJECTED", reason: data.reasonCode } : { phase: "PENDING" });
      } else if (method === "POST" && response.status === 409 && code === "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH") {
        current.conflict = true;
        current.body = undefined;
        unresolved(undefined);
      } else if (method === "POST" && (!current.uncertain || current.reentered)
        && ((response.status === 400 && (code === "INVALID_WON_AMOUNT" || code === "INVALID_CATALOG_REQUEST"))
          || (response.status === 409 && code === "UPLOAD_NOT_READY"))) {
        current.body = undefined;
        const cleared = current.reentered || forget();
        if (!current.reentered) attempt.current = undefined;
        setView({ phase: "EDITING", notice: !cleared ? "STORAGE" : code === "INVALID_WON_AMOUNT" ? "INVALID_AMOUNT" : "INVALID_INPUT" });
      } else unresolved(method === "GET" && response.status === 404 ? "NOT_FOUND" : "UNAVAILABLE");
    } catch {
      if (stillCurrent()) unresolved("UNAVAILABLE");
    } finally {
      window.clearTimeout(timeout);
      if (active.current === abort) {
        active.current = null;
        setChecking(false);
      }
    }
  }, [api, seller, access, forget]);

  useEffect(() => {
    if (!checkingStatus) return;
    let timer: number | undefined;
    let delay = 2_000;
    let stopped = false;
    function schedule() {
      window.clearTimeout(timer);
      if (document.visibilityState !== "visible" || stopped || attempt.current?.final) return;
      timer = window.setTimeout(async () => {
        await run("GET");
        delay = Math.min(delay * 2, 10_000);
        schedule();
      }, delay);
    }
    const show = () => {
      if (document.visibilityState === "visible" && attempt.current?.restored) void run("GET").finally(schedule);
      else schedule();
    };
    show();
    document.addEventListener("visibilitychange", show);
    const hint = window.setTimeout(() => setDelayed(true), 30_000);
    return () => {
      stopped = true;
      window.clearTimeout(timer);
      window.clearTimeout(hint);
      document.removeEventListener("visibilitychange", show);
    };
  }, [checkingStatus, run]);

  function start(body: unknown) {
    if (view.phase !== "EDITING" || active.current || (!seller && !access)) return;
    if (attempt.current) {
      if (attempt.current.reentered && !attempt.current.body) {
        attempt.current.body = JSON.stringify(body);
        void run("POST");
      }
      return;
    }
    const key = crypto.randomUUID();
    try {
      if (initial.blocked || view.notice === "STORAGE") throw new Error();
      if (initial.slot) sessionStorage.setItem(initial.slot, key);
    } catch { setView({ phase: "EDITING", notice: "STORAGE" }); return; }
    attempt.current = { key, body: JSON.stringify(body) };
    setDelayed(false);
    void run("POST");
  }

  function reset() {
    if (!attempt.current?.final || !forget()) return false;
    attempt.current = undefined;
    setDelayed(false);
    setView({ phase: "EDITING" });
    return true;
  }

  const canResume = view.phase === "UNKNOWN" && view.notice === "NOT_FOUND" && !attempt.current?.body;
  function resume() {
    if (!canResume || !attempt.current || active.current) return;
    attempt.current.reentered = true;
    setDelayed(false);
    setView({ phase: "EDITING" });
  }

  return { view, delayed, checking, checkingStatus, start, reset,
    canResume, resume, continuing: view.phase === "EDITING" && attempt.current?.reentered,
    canRetry: view.phase === "UNKNOWN" && Boolean(attempt.current?.body),
    retry: () => void run("POST"), check: () => void run("GET") };
}
