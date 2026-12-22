import { Link } from "react-router-dom";
import { AuctionHistoryPage, type AuctionHistoryItem } from "./AuctionHistoryPage";

import { listingHistoryStates } from "./listing-history-states";

export function MySalesHistoryPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  return <AuctionHistoryPage<AuctionHistoryItem>
    apiBaseUrl={apiBaseUrl}
    endpoint="/api/v1/me/sales"
    statuses={listingHistoryStates}
    title={() => "내 판매"}
    label="등록한 경매"
    emptyMessage="아직 등록한 경매가 없습니다."
    rowAction={item => {
      const id = encodeURIComponent(item.auctionId);
      if (item.state === "SCHEDULED") return <Link className="ui-button ui-button--secondary"
        to={`/me/sales/${id}/edit`} aria-label={item.title + " 수정·취소"}>수정·취소</Link>;
      if (item.state === "SOLD") return <Link className="ui-button ui-button--secondary"
        to={`/me/trades/${id}`} aria-label={item.title + " 거래 확인"}>거래 확인</Link>;
      if (item.state === "UNSOLD") return <Link className="ui-button ui-button--secondary"
        to={`/listings/${id}/relist`} aria-label={item.title + " 재등록"}>재등록</Link>;
      return null;
    }}
    action={<Link className="ui-button ui-button--secondary" to="/listings/new">상품 등록하기</Link>}
  />;
}
