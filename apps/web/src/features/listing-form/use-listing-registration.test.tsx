import { fixtureAccess, fixtureSubject, fixtureIssuer } from "../auth/test-member.fixture";
import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { readRegistration, registrationSlot, sameReceipt } from "./registration-receipt";
import { useListingRegistration } from "./use-listing-registration";

const api = "https://api.example.test";
const id = "3794271f-32b5-437a-b0d4-9e30072e76ec";
const pending = { registrationId: id, productId: id, state: "PENDING" } as const;
const rejected = { ...pending, state: "REJECTED", reasonCode: "START_TIME_PASSED" } as const;

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it("rejects ambiguous responses and stale or foreign receipt transitions", () => {
  for (const [status, body, post] of [
    [201, pending, true], [202, { ...pending, auctionId: id }, true],
    [200, { ...pending, state: "CREATED" }, false], [200, { ...rejected, auctionId: id }, false],
  ] as const) expect(readRegistration(status, body, post)).toBeUndefined();
  expect(readRegistration(200, rejected, false)).toEqual({ kind: "CATALOG", receipt: rejected });
  expect(sameReceipt(rejected, pending)).toBe(false);
  expect(sameReceipt(pending, { ...pending, productId: "other" })).toBe(false);
  expect(sameReceipt(pending, rejected)).toBe(true);
});

it("does not submit local registration when it cannot save the recovery key", () => {
  vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => { throw Error("storage is disabled"); });
  const request = vi.fn<typeof fetch>();
  vi.stubGlobal("fetch", request);
  const { result } = renderHook(() => useListingRegistration(api, fixtureAccess("seller")));
  act(() => result.current.start({ title: "camera" }));
  expect(result.current.view).toEqual({ phase: "EDITING", notice: "STORAGE" });
  expect(request).not.toHaveBeenCalled();
});

it("keeps the restored key when the seller corrects a rejected re-entry", async () => {
  vi.useFakeTimers();
  vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  const request = vi.fn<typeof fetch>()
    .mockResolvedValueOnce(Response.json({}, { status: 404 }))
    .mockResolvedValueOnce(Response.json({ code: "UPLOAD_NOT_READY" }, { status: 409 }))
    .mockResolvedValueOnce(Response.json(pending, { status: 202 }));
  vi.stubGlobal("fetch", request);
  const slot = registrationSlot(api, fixtureSubject("seller"), fixtureIssuer);
  sessionStorage.setItem(slot, id);
  const { result } = renderHook(() => useListingRegistration(api, fixtureAccess("seller")));
  const flush = () => act(async () => { await vi.advanceTimersByTimeAsync(0); });
  await flush();
  expect(result.current.actions.canResume).toBe(true);
  expect(result.current.actions.canRetry).toBe(false);
  act(() => result.current.resume());
  expect(request).toHaveBeenCalledTimes(1);

  act(() => result.current.start({ title: "camera" }));
  await flush();
  expect(result.current.view).toEqual({ phase: "EDITING", notice: "INVALID_INPUT" });
  expect(result.current.actions.continuing).toBe(true);

  act(() => result.current.start({ title: "camera with corrected upload" }));
  await flush();
  expect(result.current.view).toEqual({ phase: "PENDING" });
  expect(sessionStorage.getItem(slot)).toBe(id);
  expect(request.mock.calls.map(([, init]) => [init?.method, new Headers(init?.headers).get("Idempotency-Key")]))
    .toEqual([["GET", id], ["POST", id], ["POST", id]]);
});

it("does not reopen editing or retransmission if an acknowledged receipt is temporarily not found", async () => {
  const request = vi.fn<typeof fetch>()
    .mockResolvedValueOnce(Response.json(pending, { status: 202 }))
    .mockResolvedValueOnce(Response.json({}, { status: 404 }))
    .mockResolvedValueOnce(Response.json({ ...pending, state: "CREATED", auctionId: id }));
  vi.stubGlobal("fetch", request);
  const { result } = renderHook(() => useListingRegistration(api, fixtureAccess("seller")));
  act(() => result.current.start({ title: "camera" }));
  await waitFor(() => expect(result.current.view).toEqual({ phase: "PENDING" }));
  act(() => result.current.check());
  await waitFor(() => expect(result.current.view).toEqual({ phase: "PENDING", notice: "NOT_FOUND" }));
  expect(result.current.actions.canRetry).toBe(false);
  expect(result.current.actions.canResume).toBe(false);
  act(() => result.current.check());
  await waitFor(() => expect(result.current.view).toEqual({ phase: "CREATED", auctionId: id }));
  expect(request.mock.calls.map(([, init]) => init?.method)).toEqual(["POST", "GET", "GET"]);
});

it("pauses hidden-tab polling, backs off, marks delay and stops upon rejection", async () => {
  vi.useFakeTimers();
  const visibility = vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  const request = vi.fn<typeof fetch>().mockImplementation(async () => Response.json(pending));
  vi.stubGlobal("fetch", request);
  sessionStorage.setItem(registrationSlot(api, fixtureSubject("seller"), fixtureIssuer), id);
  const { result } = renderHook(() => useListingRegistration(api, fixtureAccess("seller")));
  const advance = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });
  await advance(0);
  expect(request).toHaveBeenCalledTimes(1);
  await advance(2_000);
  expect(request).toHaveBeenCalledTimes(2);
  await advance(3_999);
  expect(request).toHaveBeenCalledTimes(2);
  await advance(1);
  expect(request).toHaveBeenCalledTimes(3);
  visibility.mockReturnValue("hidden");
  act(() => document.dispatchEvent(new Event("visibilitychange")));
  await advance(30_000);
  expect(request).toHaveBeenCalledTimes(3);
  expect(result.current.delayed).toBe(true);
  visibility.mockReturnValue("visible");
  request.mockResolvedValueOnce(Response.json(rejected));
  act(() => document.dispatchEvent(new Event("visibilitychange")));
  await advance(10_000);
  expect(result.current.view).toEqual({ phase: "REJECTED", reason: "START_TIME_PASSED" });
  await advance(60_000);
  expect(request).toHaveBeenCalledTimes(4);
  act(() => { expect(result.current.reset()).toBe(true); });
  expect(sessionStorage.length).toBe(0);
  expect(result.current.view.phase).toBe("EDITING");
});

it("aborts one in-flight lookup on exit and ignores its late result for another seller", async () => {
  vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  let finish!: (response: Response) => void;
  const request = vi.fn<typeof fetch>().mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
  vi.stubGlobal("fetch", request);
  sessionStorage.setItem(registrationSlot(api, fixtureSubject("seller"), fixtureIssuer), id);
  const original = renderHook(() => useListingRegistration(api, fixtureAccess("seller")));
  act(() => original.result.current.check());
  expect(request).toHaveBeenCalledTimes(1);
  const signal = request.mock.calls[0]?.[1]?.signal;
  original.unmount();
  expect(signal?.aborted).toBe(true);

  const other = renderHook(() => useListingRegistration(api, fixtureAccess("other-seller")));
  await act(async () => finish(Response.json({ ...pending, state: "CREATED", auctionId: id })));
  expect(other.result.current.view.phase).toBe("EDITING");
  expect(request).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem(registrationSlot(api, fixtureSubject("seller"), fixtureIssuer))).toBe(id);
});

it("recovers the same Cognito receipt after a lost response without resubmitting or sharing keys", async () => {
  vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  const request = vi.fn<typeof fetch>()
    .mockRejectedValueOnce(new Error("response lost"))
    .mockResolvedValueOnce(Response.json({ ...pending, state: "CREATED", auctionId: id }));
  vi.stubGlobal("fetch", request);
  const owner = "11111111-1111-4111-8111-111111111111";
  const other = "22222222-2222-4222-8222-222222222222";
  const access = (sub: string, iss = "https://issuer.example.test/pool", suffix = "sig") => ({
    token: () => "header." + btoa(JSON.stringify({ sub, iss })).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "") + "." + suffix,
    unauthorized: vi.fn(),
  });
  const original = renderHook(() => useListingRegistration(api, access(owner)));
  act(() => original.result.current.start({ title: "camera" }));
  await waitFor(() => expect(original.result.current.view.phase).toBe("UNKNOWN"));
  const key = new Headers(request.mock.calls[0]![1]?.headers).get("Idempotency-Key");
  expect(key).toBeTruthy();
  expect(sessionStorage.length).toBe(1);
  expect(sessionStorage.getItem(sessionStorage.key(0)!)).toBe(key);
  original.unmount();

  for (const [address, credential] of [
    [api, access(other)], [api, access(owner, "https://another.example.test/pool")],
    ["https://another-api.example.test", access(owner)],
  ] as const) {
    const foreign = renderHook(() => useListingRegistration(address, credential));
    expect(foreign.result.current.view.phase).toBe("EDITING");
    foreign.unmount();
  }
  expect(request).toHaveBeenCalledTimes(1);

  const replacement = access(owner, undefined, "replacement");
  const restored = renderHook(() => useListingRegistration(api, replacement));
  await waitFor(() => expect(restored.result.current.view).toEqual({ phase: "CREATED", auctionId: id }));
  expect(request).toHaveBeenCalledTimes(2);
  const [url, init] = request.mock.calls[1]!;
  expect(url).toBe(api + "/api/v1/me/listing-registration");
  expect(init?.method).toBe("GET");
  const headers = new Headers(init?.headers);
  expect(headers.get("Idempotency-Key")).toBe(key);
  expect(headers.get("Authorization")).toBe("Bearer " + replacement.token());
  expect(headers.has("X-Actor-Id")).toBe(false);
});
