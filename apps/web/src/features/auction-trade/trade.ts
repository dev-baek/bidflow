import type { FeedbackTone } from "../../shared/ui/Feedback";

export type TradeStatus = "AWAITING_BOTH" | "AWAITING_YOU" | "AWAITING_OTHER" | "COMPLETED";
export type Trade = {
  auctionId: string; title: string; finalPrice: number; soldAt: string; role: "SELLER" | "BUYER";
  status: TradeStatus; sellerConfirmedAt: string | null; buyerConfirmedAt: string | null; completedAt: string | null;
  hasThumbnail: boolean;
};
export const tradeStatuses: Record<TradeStatus, { label: string; tone: FeedbackTone }> = {
  AWAITING_BOTH: { label: "양쪽 확인 대기", tone: "neutral" },
  AWAITING_YOU: { label: "내 확인 필요", tone: "info" },
  AWAITING_OTHER: { label: "상대 확인 대기", tone: "warning" },
  COMPLETED: { label: "거래 완료", tone: "success" },
};
export const tradeDate = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", dateStyle: "medium", timeStyle: "short", hourCycle: "h23",
});
