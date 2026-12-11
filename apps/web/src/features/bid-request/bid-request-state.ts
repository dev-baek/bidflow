import { parseWonAmount } from "../../shared/won-amount";

export type BidKind = "DIRECT" | "AUTO_MAX";
export type BidSettlement = Readonly<{ bidRequestId: string; decision: "ACCEPTED" | "REJECTED"; isHighestBidder?: boolean; reason?: string | null }>;
export type BidRequestState = Readonly<{ kind: BidKind; amount: string; mode: "EDITING" | "INVALID" | "REVIEW" | "SUBMITTING" | "RECEIVED" | "SETTLED" | "ERROR"; bidRequestId?: string; settlement?: BidSettlement }>;
export type BidRequestEvent =
  | Readonly<{ type: "KIND_CHANGED"; kind: BidKind }>
  | Readonly<{ type: "AMOUNT_CHANGED"; amount: string }>
  | Readonly<{ type: "REVIEW_REQUESTED" }>
  | Readonly<{ type: "REVIEW_CANCELLED" }>
  | Readonly<{ type: "SUBMIT_REQUESTED"; retry?: boolean }>
  | Readonly<{ type: "RECEIVED"; bidRequestId: string }>
  | Readonly<{ type: "SETTLED"; settlement: BidSettlement }>
  | Readonly<{ type: "RESULT_RECOVERED"; settlement: BidSettlement }>
  | Readonly<{ type: "INVALID_AMOUNT" }>
  | Readonly<{ type: "FAILED" }>;

export function createBidRequestState(): BidRequestState { return { kind: "DIRECT", amount: "", mode: "EDITING" }; }

export function parseBidAmount(raw: string): number | undefined {
  return parseWonAmount(raw);
}

export function recoveredBidSettlement(raw: unknown, auctionId: string, bidRequestId: string): BidSettlement | undefined {
  if (!raw || typeof raw !== "object") return undefined;
  const result = raw as Record<string, unknown>;
  if (result.auctionId !== auctionId || result.bidRequestId !== bidRequestId) return undefined;
  if (result.status === "ACCEPTED") return { bidRequestId, decision: "ACCEPTED" };
  if (result.status === "REJECTED" && typeof result.reason === "string")
    return { bidRequestId, decision: "REJECTED", reason: result.reason };
}

export function bidRequestReducer(state: BidRequestState, event: BidRequestEvent): BidRequestState {
  switch (event.type) {
    case "KIND_CHANGED": return { ...state, kind: event.kind, mode: "EDITING", bidRequestId: undefined, settlement: undefined };
    case "AMOUNT_CHANGED": return { ...state, amount: event.amount, mode: "EDITING", bidRequestId: undefined, settlement: undefined };
    case "REVIEW_REQUESTED": return parseBidAmount(state.amount) === undefined
      ? { ...state, mode: "INVALID" }
      : { ...state, mode: "REVIEW", bidRequestId: undefined, settlement: state.bidRequestId ? undefined : state.settlement };
    case "REVIEW_CANCELLED": return { ...state, mode: "EDITING" };
    case "SUBMIT_REQUESTED": return { ...state, mode: "SUBMITTING", bidRequestId: undefined, settlement: event.retry ? state.settlement : undefined };
    case "RECEIVED": return state.settlement?.bidRequestId === event.bidRequestId
      ? { ...state, mode: "SETTLED", bidRequestId: event.bidRequestId }
      : { ...state, mode: "RECEIVED", bidRequestId: event.bidRequestId, settlement: undefined };
    case "SETTLED": return state.bidRequestId !== undefined && state.bidRequestId !== event.settlement.bidRequestId
      ? state
      : { ...state, settlement: event.settlement, mode: state.bidRequestId === event.settlement.bidRequestId ? "SETTLED" : state.mode };
    case "RESULT_RECOVERED": return state.mode === "RECEIVED" && state.bidRequestId === event.settlement.bidRequestId
      ? { ...state, settlement: event.settlement, mode: "SETTLED" } : state;
    case "INVALID_AMOUNT": return { ...state, mode: "INVALID" };
    case "FAILED": return { ...state, mode: "ERROR" };
  }
}
