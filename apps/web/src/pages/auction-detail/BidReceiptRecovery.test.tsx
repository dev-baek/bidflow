import { fixtureAccess } from "../../features/auth/test-member.fixture";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { ApiError } from "../../shared/api/api-client";
import { AuctionDetailPage } from "./AuctionDetailPage";

const { subscribe } = vi.hoisted(() => ({
  subscribe: vi.fn<typeof import("../../features/auction-realtime/auction-realtime-client").subscribeAuctionUpdates>(() => () => {}),
}));
vi.mock("../../features/auction-realtime/auction-realtime-client", () => ({ subscribeAuctionUpdates: subscribe }));

const auctionId = "auction-1";
const detail = { auctionId, title: "카메라", currentPrice: 12_000, endsAt: "2030-01-01T12:00:00Z",
  status: "ACTIVE", auctionVersion: 1, outcome: null, finalPrice: null };
const ended = { ...detail, status: "ENDED", auctionVersion: 2, outcome: "UNSOLD" };
const receiptId = "930bbcf2-fcff-4b14-8ccd-8159693f3f26";
const received = { bidRequestId: receiptId, status: "RECEIVED" };
const rejected = { ...received, auctionId, status: "REJECTED", reason: "AUCTION_ENDED" };
const detailPath = "/api/v1/auctions/auction-1";
const privatePath = "/api/v1/bid-requests/" + receiptId;
const keyPath = "/api/v1/me/auctions/auction-1/bid-request";

afterEach(() => { cleanup(); sessionStorage.clear(); subscribe.mockClear(); });

function submitBid() {
  fireEvent.change(screen.getByLabelText("입찰 금액"), { target: { value: "13000" } });
  fireEvent.click(screen.getByRole("button", { name: "입찰 내용 확인" }));
  fireEvent.click(screen.getByRole("button", { name: "입찰 요청" }));
}

it.each(["live close", "editing when close", "reload after close"])("keeps the individual request distinct from the public result: %s", async (order) => {
  let snapshot: typeof detail | typeof ended = detail;
  const get = vi.fn((path: string) => Promise.resolve(path === detailPath ? snapshot : rejected));
  const post = vi.fn().mockResolvedValue(received);
  const page = (owner = "bidder") => <AuctionDetailPage auctionId={auctionId} apiBaseUrl="https://api" wsBaseUrl="wss://api"
    cognitoAccess={owner ? fixtureAccess(owner) : undefined} client={{ get, post } as unknown as import("../../shared/api/api-client").ApiClient} />;
  const first = render(page());
  await screen.findByLabelText("입찰 금액");
  submitBid();
  await screen.findByText(/요청 번호/);
  expect(JSON.parse(sessionStorage.getItem(sessionStorage.key(0)!)!))
    .toEqual({ key: post.mock.calls[0]![2]["Idempotency-Key"], bidRequestId: receiptId });
  snapshot = ended;
  if (order === "reload after close") { first.unmount(); render(page()); }
  else {
    if (order === "editing when close") fireEvent.change(screen.getByLabelText("입찰 금액"), { target: { value: "14000" } });
    act(() => subscribe.mock.calls[0]![3]());
  }
  expect(await screen.findByText("유찰")).toBeVisible();
  expect(await screen.findByText(/입찰이 거절되었습니다.*이미 마감된 경매/)).toBeVisible();
  expect(screen.queryByText("패찰했습니다")).not.toBeInTheDocument();
  expect(screen.queryByRole("form", { name: "입찰 요청" })).not.toBeInTheDocument();
  expect(get).toHaveBeenCalledWith(privatePath);
  expect(post).toHaveBeenCalledTimes(1);

  cleanup();
  get.mockClear();
  render(page("another"));
  expect(await screen.findByText("유찰")).toBeVisible();
  expect(get.mock.calls).toEqual([[detailPath]]);
});

it("looks up an unknown receipt after refresh and never sends a new key on explicit re-entry", async () => {
  const get = vi.fn((path: string) => path === detailPath ? Promise.resolve(detail) : Promise.reject(new ApiError(404)));
  const post = vi.fn().mockRejectedValueOnce(new TypeError("response lost")).mockResolvedValueOnce(received);
  const client = { get, post } as unknown as import("../../shared/api/api-client").ApiClient;
  const page = <AuctionDetailPage auctionId={auctionId} apiBaseUrl="https://api" wsBaseUrl="wss://api" cognitoAccess={fixtureAccess("bidder")} client={client} />;
  const first = render(page);
  await screen.findByLabelText("입찰 금액");
  submitBid();
  await screen.findByText(/접수 여부를 확인하지 못했어요/);
  const key = post.mock.calls[0]![2]["Idempotency-Key"];
  first.unmount();

  render(page);
  await waitFor(() => expect(get).toHaveBeenCalledWith(keyPath, { "Idempotency-Key": key }));
  expect(post).toHaveBeenCalledTimes(1);
  submitBid();
  await screen.findByText(/요청 번호/);
  expect(post.mock.calls[1]![2]["Idempotency-Key"]).toBe(key);
});
