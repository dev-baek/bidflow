import { Link, NavLink, Outlet } from "react-router-dom";
import { PageLayout } from "../../shared/ui/PageLayout";

export function MyActivityLayout() {
  return <PageLayout width="form">
    <div className="member-page">
      <h1>마이페이지</h1>
      <nav className="member-page__nav" aria-label="마이페이지 메뉴">
        <NavLink to="/me" end>경매 활동</NavLink>
        <NavLink to="/me/bids">내 입찰</NavLink>
        <NavLink to="/me/settings">계정 설정</NavLink>
      </nav>
      <Outlet />
    </div>
  </PageLayout>;
}

export function MyActivityPage() {
  return <section className="member-activity" aria-labelledby="member-activity-title">
    <h2 id="member-activity-title">경매 활동</h2>
    <div className="member-activity__grid">
      <section className="member-card" aria-labelledby="member-browse-title">
        <h3 id="member-browse-title">입찰할 상품 찾기</h3>
        <Link className="ui-button ui-button--secondary ui-button--md" to="/listings?sort=RELEVANCE">경매 둘러보기</Link>
      </section>
      <section className="member-card" aria-labelledby="member-sell-title">
        <h3 id="member-sell-title">내 상품 판매하기</h3>
        <Link className="ui-button ui-button--secondary ui-button--md" to="/listings/new">상품 등록</Link>
      </section>
    </div>
  </section>;
}
