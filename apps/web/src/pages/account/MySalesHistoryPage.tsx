import { Link } from "react-router-dom";
import { AuctionHistoryPage, type AuctionHistoryItem } from "./AuctionHistoryPage";

const salesStates = {
  SCHEDULED: { label: "예정", tone: "neutral" },
  ACTIVE: { label: "진행 중", tone: "info" },
  FINALIZING: { label: "마감 처리 중", tone: "warning" },
  SOLD: { label: "낙찰 확정", tone: "success" },
  UNSOLD: { label: "유찰", tone: "neutral" },
  CANCELLED: { label: "취소", tone: "neutral" },
} as const;

export function MySalesHistoryPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  return <AuctionHistoryPage<AuctionHistoryItem>
    apiBaseUrl={apiBaseUrl}
    endpoint="/api/v1/me/sales"
    statuses={salesStates}
    title={() => "내 판매"}
    label="등록한 경매"
    emptyMessage="아직 등록한 경매가 없습니다."
    action={<Link className="ui-button ui-button--secondary" to="/listings/new">상품 등록하기</Link>}
  />;
}
