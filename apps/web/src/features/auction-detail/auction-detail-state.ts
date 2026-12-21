export type AuctionDetail = Readonly<{
  auctionId: string;
  title: string;
  hasThumbnail?: boolean;
  currentPrice: number;
  startingPrice?: number;
  minimumBid?: number | null;
  acceptedBidCount?: number;
  product?: { categoryId: string; conditionGrade: string | null; description: string | null } | null;
  startsAt?: string;
  endsAt: string;
  serverTime?: string;
  status: "SCHEDULED" | "ACTIVE" | "ENDED" | "CANCELLED";
  auctionVersion: number;
  outcome: "SOLD" | "UNSOLD" | null;
  finalPrice: number | null;
}>;

export type AuctionTimeAnchor = Readonly<{ serverTimeMs: number; receivedAt: number }>;

function parseServerTime(value: unknown): number | undefined {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(value)) return;
  const timestamp = Date.parse(value);
  if (Number.isFinite(timestamp) && new Date(timestamp).toISOString().slice(0, 19) === value.slice(0, 19)) return timestamp;
}

export function estimatedServerTime(anchor: AuctionTimeAnchor, monotonicNow: number): number {
  return anchor.serverTimeMs + Math.max(0, monotonicNow - anchor.receivedAt);
}

export function scheduledOpeningAt(detail: AuctionDetail): number | undefined {
  return detail.status === "SCHEDULED" ? parseServerTime(detail.startsAt) : undefined;
}

export type AuctionDetailState =
  | Readonly<{ mode: "LOADING" }>
  | Readonly<{ mode: "READY"; detail: AuctionDetail; timeAnchor?: AuctionTimeAnchor; refreshFailed?: true; extended?: true }>
  | Readonly<{ mode: "NOT_FOUND" }>
  | Readonly<{ mode: "ERROR" }>;

export type AuctionDetailEvent =
  | Readonly<{ type: "SNAPSHOT_LOADED"; detail: AuctionDetail; receivedAt: number }>
  | Readonly<{ type: "NOT_FOUND" }>
  | Readonly<{ type: "LOAD_FAILED" }>;

export function createAuctionDetailState(): AuctionDetailState {
  return { mode: "LOADING" };
}

export function auctionDetailReducer(state: AuctionDetailState, event: AuctionDetailEvent): AuctionDetailState {
  switch (event.type) {
    case "SNAPSHOT_LOADED": {
      const next = event.detail;
      let timeAnchor: AuctionTimeAnchor | undefined;
      let extended = false;
      if (state.mode === "READY" && state.detail.auctionId === next.auctionId) {
        const current = state.detail;
        if (next.auctionVersion < current.auctionVersion) return state;
        const terminal = current.status === "ENDED" || current.status === "CANCELLED";
        if (next.auctionVersion === current.auctionVersion
          && (Date.parse(next.endsAt) < Date.parse(current.endsAt) || (terminal && next.status !== current.status))) return state;
        timeAnchor = state.timeAnchor;
        extended = Boolean(state.extended || Date.parse(next.endsAt) > Date.parse(current.endsAt));
      }
      const serverTimeMs = parseServerTime(next.serverTime);
      if (serverTimeMs !== undefined && (!timeAnchor || serverTimeMs > timeAnchor.serverTimeMs)) {
        timeAnchor = { serverTimeMs, receivedAt: event.receivedAt };
      }
      return { mode: "READY", detail: next, timeAnchor, ...(extended ? { extended: true } : {}) };
    }
    case "NOT_FOUND": return { mode: "NOT_FOUND" };
    case "LOAD_FAILED": return state.mode === "READY" ? { ...state, refreshFailed: true } : { mode: "ERROR" };
  }
}
