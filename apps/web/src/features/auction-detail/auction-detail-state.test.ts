import { describe, expect, it } from "vitest";
import { auctionDetailReducer, createAuctionDetailState, estimatedServerTime, type AuctionDetail } from "./auction-detail-state";

const detail: AuctionDetail = {
  auctionId: "auction-1", title: "카메라", hasThumbnail: false, currentPrice: 21_000,
  endsAt: "2030-01-01T12:00:00Z", status: "ACTIVE", auctionVersion: 2, outcome: null, finalPrice: null,
};

const loaded = (value: AuctionDetail, receivedAt = 0) => ({
  type: "SNAPSHOT_LOADED", detail: value, receivedAt,
} as const);

describe("auctionDetailReducer", () => {
  it("transitions from loading to the authoritative REST snapshot", () => {
    expect(auctionDetailReducer(createAuctionDetailState(), loaded(detail)))
      .toEqual({ mode: "READY", detail });
  });

  it("distinguishes missing auctions from transient loading failures", () => {
    expect(auctionDetailReducer(createAuctionDetailState(), { type: "NOT_FOUND" })).toEqual({ mode: "NOT_FOUND" });
    expect(auctionDetailReducer(createAuctionDetailState(), { type: "LOAD_FAILED" })).toEqual({ mode: "ERROR" });
  });

  it("keeps the current snapshot when a delayed response has an older version or same-version shorter deadline", () => {
    const ready = { mode: "READY", detail } as const;
    for (const stale of [
      { ...detail, auctionVersion: 1, currentPrice: 10_000 },
      { ...detail, endsAt: "2030-01-01T11:55:00Z" },
    ]) {
      expect(auctionDetailReducer(ready, loaded(stale))).toBe(ready);
    }
    const ended = { ...detail, status: "ENDED", outcome: "SOLD", finalPrice: 21_000 } as const;
    const closed = auctionDetailReducer(ready, loaded(ended));
    expect(closed).toEqual({ mode: "READY", detail: ended });
    expect(auctionDetailReducer(closed, loaded(detail))).toBe(closed);
  });

  it("keeps the last snapshot on a transient refresh failure and clears the warning on recovery", () => {
    const failed = auctionDetailReducer({ mode: "READY", detail }, { type: "LOAD_FAILED" });
    expect(failed).toEqual({ mode: "READY", detail, refreshFailed: true });
    expect(auctionDetailReducer(failed, loaded(detail))).toEqual({ mode: "READY", detail });
  });

  it("updates the raw clock only for an accepted, newer server sample", () => {
    const initial = { ...detail, serverTime: "2030-01-01T11:55:00.123456Z" };
    const ready = auctionDetailReducer(createAuctionDetailState(), loaded(initial, 10));
    const anchor = { serverTimeMs: Date.parse(initial.serverTime), receivedAt: 10 };
    expect(ready).toMatchObject({ timeAnchor: anchor });
    for (const serverTime of [undefined, initial.serverTime, "2030-01-01T11:54:59Z", "2030-02-30T00:00:00Z"]) {
      expect(auctionDetailReducer(ready, loaded({ ...initial, serverTime }, 70))).toMatchObject({ timeAnchor: anchor });
    }
    const next = { ...initial, serverTime: "2030-01-01T11:55:02Z" };
    expect(auctionDetailReducer(ready, loaded({ ...next, auctionVersion: 1 }, 100))).toBe(ready);
    expect(auctionDetailReducer(ready, loaded(next, 100))).toMatchObject({
      timeAnchor: { serverTimeMs: Date.parse(next.serverTime), receivedAt: 100 },
    });
    expect(auctionDetailReducer(ready, loaded({ ...detail, auctionId: "auction-2" }, 100))).not.toMatchObject({ timeAnchor: anchor });
    expect(auctionDetailReducer(ready, { type: "LOAD_FAILED" })).toMatchObject({ timeAnchor: anchor, refreshFailed: true });
    expect(estimatedServerTime(anchor, 9)).toBe(anchor.serverTimeMs);
    expect(estimatedServerTime(anchor, 1_010)).toBe(anchor.serverTimeMs + 1_000);
  });
});
