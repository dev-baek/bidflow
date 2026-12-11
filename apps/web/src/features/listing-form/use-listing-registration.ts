import { useCallback, useEffect, useRef, useState } from "react";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import {
  beginRegistrationRequest, initialRegistration, receiveRegistration, registrationActions,
  registrationStorageFailed, resumeRegistration, stageRegistration,
  type RegistrationMethod, type RegistrationResponse, type RegistrationState,
} from "./listing-registration-state";
import { cognitoReceiptScope, isRegistrationKey, registrationSlot } from "./registration-receipt";

function restore(api: string, seller?: string, issuer?: string) {
  if (!seller) return {};
  try {
    const slot = registrationSlot(api, seller, issuer);
    const key = sessionStorage.getItem(slot);
    if (key !== null && !isRegistrationKey(key)) return { blocked: true };
    return { slot, key: key ?? undefined };
  } catch { return { blocked: true }; }
}

export function useListingRegistration(api: string, seller?: string, access?: AccessTokenSource) {
  const [initial] = useState(() => {
    if (!access) return restore(api, seller);
    const owner = cognitoReceiptScope(access.token());
    return owner ? restore(api, owner.seller, owner.issuer) : { blocked: true };
  });
  const [state, setState] = useState(() => initialRegistration(initial.key, initial.blocked));
  // Publish the same snapshot synchronously to callbacks and then to React.
  const latest = useRef(state);
  const update = useCallback((next: RegistrationState) => {
    latest.current = next;
    setState(next);
  }, []);
  const active = useRef<AbortController | null>(null);
  const [delayed, setDelayed] = useState(false);
  const [checking, setChecking] = useState(false);
  const actions = registrationActions(state);
  const { canCheck } = actions;

  useEffect(() => () => { active.current?.abort(); active.current = null; }, []);

  const forget = useCallback(() => {
    try {
      if (initial.slot) sessionStorage.removeItem(initial.slot);
      return !initial.blocked;
    } catch { return false; }
  }, [initial]);

  const run = useCallback(async (method: RegistrationMethod) => {
    if (active.current || (!seller && !access)) return;
    const current = beginRegistrationRequest(latest.current, method);
    if (!current) return;
    const abort = new AbortController();
    active.current = abort;
    const timeout = window.setTimeout(() => abort.abort(), 8_000);
    const { key, body: requestBody } = current.attempt;
    const finish = (response?: RegistrationResponse) => {
      if (active.current !== abort || latest.current !== current) return;
      const next = receiveRegistration(current, method, response);
      update(next.clearStoredKey && !forget() ? registrationStorageFailed(next.state) : next.state);
    };
    update(current);
    if (method === "GET") setChecking(true);
    try {
      const request = access ? protectApiRequest(api, fetch, access) : fetch;
      const response = await request(joinApiUrl(api, method === "POST" ? "/api/v1/listings" : "/api/v1/me/listing-registration"), {
        method, signal: abort.signal, redirect: "error", cache: "no-store",
        headers: {
          Accept: "application/json", "Idempotency-Key": key,
          ...(!access && seller ? { "X-Actor-Id": seller } : {}),
          ...(method === "POST" ? { "Content-Type": "application/json" } : {}),
        },
        body: method === "POST" ? requestBody : undefined,
      });
      const body: unknown = await response.json().catch(() => undefined);
      finish(abort.signal.aborted ? undefined : { status: response.status, body });
    } catch {
      finish();
    } finally {
      window.clearTimeout(timeout);
      if (active.current === abort) {
        active.current = null;
        setChecking(false);
      }
    }
  }, [api, seller, access, forget, update]);

  useEffect(() => {
    if (!canCheck) return;
    let timer: number | undefined;
    let delay = 2_000;
    let stopped = false;
    function schedule() {
      window.clearTimeout(timer);
      if (document.visibilityState !== "visible" || stopped || !registrationActions(latest.current).canCheck) return;
      timer = window.setTimeout(async () => {
        await run("GET");
        delay = Math.min(delay * 2, 10_000);
        schedule();
      }, delay);
    }
    const show = () => {
      if (document.visibilityState === "visible" && latest.current.attempt?.restored) void run("GET").finally(schedule);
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
  }, [canCheck, run]);

  function start(body: unknown) {
    const current = latest.current;
    if (active.current || (!seller && !access) || !registrationActions(current).canSubmit) return;
    const key = current.attempt?.key ?? crypto.randomUUID();
    if (!current.attempt) {
      try {
        if (initial.slot) sessionStorage.setItem(initial.slot, key);
      } catch { update(registrationStorageFailed(current)); return; }
      setDelayed(false);
    }
    update(stageRegistration(current, key, JSON.stringify(body)));
    void run("POST");
  }

  function reset() {
    if (!registrationActions(latest.current).canReset || !forget()) return false;
    setDelayed(false);
    update(initialRegistration());
    return true;
  }

  function resume() {
    if (active.current) return;
    const next = resumeRegistration(latest.current);
    if (next === latest.current) return;
    setDelayed(false);
    update(next);
  }

  return { view: state.view, actions, delayed, checking, start, reset, resume,
    retry: () => void run("POST"), check: () => void run("GET") };
}
