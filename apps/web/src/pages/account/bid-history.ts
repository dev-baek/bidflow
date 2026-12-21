export const bidHistoryStates = {
  LEADING: { label: "현재 선두", tone: "info" },
  OUTBID: { label: "추월됨", tone: "warning" },
  FINALIZING: { label: "마감 처리 중", tone: "warning" },
  WON: { label: "낙찰", tone: "success" },
  LOST: { label: "패찰", tone: "neutral" },
  UNSOLD: { label: "유찰", tone: "neutral" },
  CANCELLED: { label: "취소", tone: "neutral" },
} as const;

export type BidHistoryState = keyof typeof bidHistoryStates;
export type BidEntry = {
  auctionId: string;
  title: string;
  hasThumbnail: boolean;
  state: BidHistoryState;
  lastBidKind: "DIRECT" | "AUTO_MAX";
  lastSubmittedAmount: number;
  currentPrice: number;
  finalPrice: number | null;
  endsAt: string;
};

export type BidHistoryPage = { items: BidEntry[]; nextCursor: string | null };
