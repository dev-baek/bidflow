import { act, cleanup, renderHook } from "@testing-library/react";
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
  const { result } = renderHook(() => useListingRegistration(api, "seller"));
  act(() => result.current.start({ title: "camera" }));
  expect(result.current.view).toEqual({ phase: "EDITING", notice: "STORAGE" });
  expect(request).not.toHaveBeenCalled();
});

it("pauses hidden-tab polling, backs off, marks delay and stops upon rejection", async () => {
  vi.useFakeTimers();
  const visibility = vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  const request = vi.fn<typeof fetch>().mockImplementation(async () => Response.json(pending));
  vi.stubGlobal("fetch", request);
  sessionStorage.setItem(registrationSlot(api, "seller"), id);
  const { result } = renderHook(() => useListingRegistration(api, "seller"));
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
  sessionStorage.setItem(registrationSlot(api, "seller"), id);
  const original = renderHook(() => useListingRegistration(api, "seller"));
  act(() => original.result.current.check());
  expect(request).toHaveBeenCalledTimes(1);
  const signal = request.mock.calls[0]?.[1]?.signal;
  original.unmount();
  expect(signal?.aborted).toBe(true);

  const other = renderHook(() => useListingRegistration(api, "other-seller"));
  await act(async () => finish(Response.json({ ...pending, state: "CREATED", auctionId: id })));
  expect(other.result.current.view.phase).toBe("EDITING");
  expect(request).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem(registrationSlot(api, "seller"))).toBe(id);
});
