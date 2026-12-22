import { createBrowserRouter, Navigate, useParams } from "react-router-dom";
import { HomePage } from "../pages/home/HomePage";
import { ListingCreatePage } from "../pages/listing-create/ListingCreatePage";
import { ListingSearchPage, type SearchReturnSlot } from "../pages/listing-search/ListingSearchPage";
import { NotFoundPage } from "../pages/not-found/NotFoundPage";
import { LoginPage } from "../pages/auth/LoginPage";
import { AccountPage } from "../pages/auth/AccountPage";
import { RequireAuthenticated } from "../pages/auth/RequireAuthenticated";
import { MyWatchlistPage } from "../pages/account/MyWatchlistPage";
import { WatchlistProvider } from "../features/watchlist/watchlist";
import { SellerAuctionPage, SellerAuctionRelistPage } from "../pages/account/SellerAuctionPage";
import { SellerProductPage } from "../pages/account/SellerProductPage";
import { MySalesHistoryPage } from "../pages/account/MySalesHistoryPage";
import { MyBidHistoryPage } from "../pages/account/MyBidHistoryPage";
import { MyActivityLayout, MyActivityPage } from "../pages/account/MyActivityPage";
import { MemberAccountPage } from "../pages/auth/MemberAccountPage";
import { AuctionDetailPage } from "../pages/auction-detail/AuctionDetailPage";
import { useAuth } from "../features/auth/auth-context";
import { AuctionNotificationsPage } from "../pages/account/AuctionNotificationsPage";
import { AuctionTradeHistoryPage } from "../pages/account/AuctionTradeHistoryPage";
import { AuctionTradePage } from "../pages/account/AuctionTradePage";
import { SiteLayout } from "./SiteLayout";

export function createAppRouter(apiBaseUrl: string, wsBaseUrl: string) {
  const searchReturn: SearchReturnSlot = {};
  return createBrowserRouter([
    {
      path: "/login",
      element: <LoginPage />,
    },
    { path: "/signup", element: <AccountPage key="signup" mode="signup" /> },
    { path: "/auth/verify-email", element: <AccountPage key="verify" mode="verify" /> },
    { path: "/auth/reset-password", element: <AccountPage key="reset" mode="reset" /> },
    { path: "/auth/callback", element: <Navigate to="/login" replace /> },
    {
      element: <WatchlistProvider apiBaseUrl={apiBaseUrl}><SiteLayout apiBaseUrl={apiBaseUrl} /></WatchlistProvider>,
      children: [
        { path: "/", element: <HomePage /> },
        { path: "/listings", element: <ListingSearchPage apiBaseUrl={apiBaseUrl} returnSlot={searchReturn} /> },
        { path: "/auctions/:auctionId", element: <AuctionDetailRoute apiBaseUrl={apiBaseUrl} wsBaseUrl={wsBaseUrl} /> },
        { element: <RequireAuthenticated />, children: [
          { path: "/me", element: <MyActivityLayout />, children: [
            { index: true, element: <MyActivityPage apiBaseUrl={apiBaseUrl} /> },
            { path: "bids", element: <MyBidHistoryPage apiBaseUrl={apiBaseUrl} /> },
            { path: "sales", element: <MySalesHistoryPage apiBaseUrl={apiBaseUrl} /> },
            { path: "sales/:auctionId/edit", element: <SellerAuctionRoute apiBaseUrl={apiBaseUrl} /> },
            { path: "sales/:auctionId/product", element: <SellerAuctionRoute apiBaseUrl={apiBaseUrl} product /> },
            { path: "trades", element: <AuctionTradeHistoryPage apiBaseUrl={apiBaseUrl} /> },
            { path: "trades/:auctionId", element: <AuctionTradePage apiBaseUrl={apiBaseUrl} /> },
            { path: "notifications", element: <AuctionNotificationsPage apiBaseUrl={apiBaseUrl} /> },
            { path: "watchlist", element: <MyWatchlistPage apiBaseUrl={apiBaseUrl} /> },
            { path: "settings", element: <MemberAccountPage apiBaseUrl={apiBaseUrl} /> },
          ] },
          { path: "/listings/new", element: <ListingCreateRoute apiBaseUrl={apiBaseUrl} /> },
          { path: "/listings/:auctionId/relist", element: <SellerAuctionRoute apiBaseUrl={apiBaseUrl} relist /> },
        ] },
        { path: "*", element: <NotFoundPage /> },
      ],
    },
  ]);
}

function ListingCreateRoute({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { cognitoAccess } = useAuth();
  return <ListingCreatePage key={cognitoAccess?.id} apiBaseUrl={apiBaseUrl} cognitoAccess={cognitoAccess} />;
}

function SellerAuctionRoute({ apiBaseUrl, relist, product }: Readonly<{ apiBaseUrl: string; relist?: boolean; product?: boolean }>) {
  const { auctionId } = useParams();
  const { cognitoAccess } = useAuth();
  if (!auctionId || !cognitoAccess) return <NotFoundPage />;
  const Page = product ? SellerProductPage : relist ? SellerAuctionRelistPage : SellerAuctionPage;
  return <Page key={cognitoAccess.id + ":" + auctionId} apiBaseUrl={apiBaseUrl}
    auctionId={auctionId} access={cognitoAccess} />;
}

function AuctionDetailRoute({ apiBaseUrl, wsBaseUrl }: Readonly<{ apiBaseUrl: string; wsBaseUrl: string }>) {
  const { auctionId } = useParams();
  const { cognitoAccess } = useAuth();
  return auctionId ? <AuctionDetailPage key={cognitoAccess?.id} auctionId={auctionId} apiBaseUrl={apiBaseUrl} wsBaseUrl={wsBaseUrl} cognitoAccess={cognitoAccess} /> : <NotFoundPage />;
}
