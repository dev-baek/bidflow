import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError, type ApiClient } from "../../shared/api/api-client";
import { BidRequestForm } from "./BidRequestForm";

afterEach(cleanup);

function submitBid(view: Pick<typeof screen, "getByRole">) {
  fireEvent.click(view.getByRole("button", { name: "입찰 내용 확인" }));
  fireEvent.click(view.getByRole("button", { name: "입찰 요청" }));
}

describe("BidRequestForm", () => {
  it("recovers a private result from storage when no settlement message arrives", async () => {
    const post = vi.fn().mockResolvedValue({ bidRequestId: "pending-1", status: "RECEIVED" });
    const get = vi.fn().mockResolvedValue({
      bidRequestId: "pending-1", auctionId: "auction-1", status: "REJECTED", reason: "BID_TOO_LOW",
    });
    render(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={{ get, post }} />);
    fireEvent.change(screen.getByLabelText("입찰 금액"), { target: { value: "12000" } });
    submitBid(screen);
    await screen.findByText(/요청 번호: pending-1/);
    fireEvent.click(screen.getByRole("button", { name: "내 입찰 결과 확인" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("입찰이 거절되었습니다. 입찰 금액이 낮습니다.");
    expect(get).toHaveBeenCalledExactlyOnceWith("/api/v1/bid-requests/pending-1", { "X-Actor-Id": "local-bidder" });
    expect(post).toHaveBeenCalledOnce();
  });

  it("checks once when a pending request reconnects and does not invent the highest bidder flag", async () => {
    const post = vi.fn().mockResolvedValue({ bidRequestId: "waiting", status: "RECEIVED" });
    const get = vi.fn().mockResolvedValue({ bidRequestId: "waiting", auctionId: "auction-1", status: "ACCEPTED" });
    const client: ApiClient = { post, get };
    const page = (reconnecting = false) => <BidRequestForm auctionId="auction-1" client={client} reconnecting={reconnecting} />;
    const { rerender } = render(page());
    fireEvent.change(screen.getByLabelText("입찰 금액"), { target: { value: "12000" } });
    submitBid(screen);
    await screen.findByText(/요청 번호: waiting/);
    rerender(page(true));
    expect(get).not.toHaveBeenCalled();
    rerender(page());
    await screen.findByText("입찰이 승인되었습니다.");
    expect(get).toHaveBeenCalledOnce();
    expect(screen.queryByText(/최고 입찰자/)).not.toBeInTheDocument();
  });

  it("shows a server amount error without clearing the entered number", async () => {
    const post = vi.fn().mockRejectedValue(new ApiError(400, "INVALID_WON_AMOUNT"));
    render(<BidRequestForm auctionId="auction-1" client={{ get: vi.fn(), post }} />);
    const amount = screen.getByLabelText("입찰 금액");
    fireEvent.change(amount, { target: { value: "10" } });
    submitBid(screen);
    await waitFor(() => expect(amount).toHaveAttribute("aria-invalid", "true"));
    expect(amount).toHaveValue("10");
    expect(amount).toHaveAccessibleDescription(/10원 이상/);
  });

  it.each([true, false])("labels an approved result as a past processing-time fact (highest=%s)", async (isHighestBidder) => {
    const client: ApiClient = { get: async <T,>() => ({} as T),
      post: async <T,>() => ({ bidRequestId: "request-1", status: "RECEIVED" } as T) };
    const { container, rerender } = render(<BidRequestForm auctionId="auction-1" actorId="bidder" client={client} />);
    const form = within(container);
    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "12000" } });
    submitBid(form);
    await form.findByText(/요청 번호: request-1/);
    rerender(<BidRequestForm auctionId="auction-1" actorId="bidder" client={client} bidUnavailable
      settlement={{ bidRequestId: "request-1", decision: "ACCEPTED", isHighestBidder }} />);
    await waitFor(() => expect(form.getByRole("status")).toHaveTextContent(isHighestBidder
      ? "입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자였습니다."
      : "입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자가 아니었습니다."));
    expect(form.queryByText(/현재 최고 입찰자/)).not.toBeInTheDocument();
    expect(form.getByRole("button", { name: "입찰 내용 확인" })).toBeDisabled();
  });

  it("never describes a rejected request as an approval even if the flag is true", async () => {
    const client: ApiClient = { get: async <T,>() => ({} as T),
      post: async <T,>() => ({ bidRequestId: "rejected", status: "RECEIVED" } as T) };
    const { container, rerender } = render(<BidRequestForm auctionId="auction-1" actorId="bidder" client={client} />);
    const form = within(container);
    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "12000" } });
    submitBid(form);
    await form.findByText(/요청 번호: rejected/);
    rerender(<BidRequestForm auctionId="auction-1" actorId="bidder" client={client}
      settlement={{ bidRequestId: "rejected", decision: "REJECTED", isHighestBidder: true, reason: "BID_TOO_LOW" }} />);
    const feedback = within(await form.findByRole("region", { name: "내 입찰 요청 상태" }));
    expect(feedback.getByRole("alert")).toHaveTextContent("입찰이 거절되었습니다. 입찰 금액이 낮습니다.");
    expect(form.queryByText(/입찰이 승인되었습니다|처리 당시|현재 최고 입찰자/)).not.toBeInTheDocument();
  });

  it("clears the previous approval on editing and ignores that request while awaiting a new result", async () => {
    const post = vi.fn().mockResolvedValueOnce({ bidRequestId: "old", status: "RECEIVED" })
      .mockResolvedValueOnce({ bidRequestId: "new", status: "RECEIVED" });
    const client: ApiClient = { get: async <T,>() => ({} as T), post };
    const { container, rerender } = render(<BidRequestForm auctionId="auction-1" actorId="bidder" client={client} />);
    const form = within(container);
    const result = (id: string) => <BidRequestForm auctionId="auction-1" actorId="bidder" client={client}
      settlement={{ bidRequestId: id, decision: "ACCEPTED", isHighestBidder: true }} />;
    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "11000" } });
    submitBid(form);
    await form.findByText(/요청 번호: old/);
    rerender(result("old"));
    await form.findByText(/입찰이 승인되었습니다/);
    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "13000" } });
    expect(form.queryByText(/입찰이 승인되었습니다/)).not.toBeInTheDocument();
    submitBid(form);
    await form.findByText(/요청 번호: new/);
    rerender(result("old"));
    expect(form.queryByText(/입찰이 승인되었습니다/)).not.toBeInTheDocument();
    rerender(result("new"));
    await form.findByText(/입찰이 승인되었습니다/);
  });
  it("sends an asynchronous direct bid request and shows only its receipt", async () => {
    let receivedRequest: readonly unknown[] = [];
    const post: ApiClient["post"] = async <T,>(path: string, body: unknown, headers?: Record<string, string>) => {
      receivedRequest = [path, body, headers];
      return { bidRequestId: "request-1", status: "RECEIVED" } as T;
    };
    const client: ApiClient = { get: async <T,>() => ({} as T), post };
    render(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={client} />);

    fireEvent.change(screen.getByLabelText("입찰 금액"), { target: { value: "21000" } });
    submitBid(screen);

    await waitFor(() => expect(receivedRequest).not.toEqual([]));
    expect(receivedRequest[0]).toBe("/api/v1/auctions/auction-1/bid-requests");
    expect(receivedRequest[1]).toEqual({ bidKind: "DIRECT", amount: 21000 });
    expect(receivedRequest[2]).toMatchObject({ "X-Actor-Id": "local-bidder" });
    expect(await screen.findByRole("status")).toHaveTextContent("요청 번호: request-1");
  });

  it("shows only the matching private settlement result", async () => {
    const client: ApiClient = {
      get: async <T,>() => ({} as T),
      post: async <T,>() => ({ bidRequestId: "request-1", status: "RECEIVED" } as T),
    };
    const { rerender, container } = render(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={client} />);
    const form = within(container);

    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "21000" } });
    submitBid(form);
    await waitFor(() => expect(form.getByRole("status")).toHaveTextContent("요청 번호: request-1"));
    rerender(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={client}
      settlement={{ bidRequestId: "request-1", decision: "ACCEPTED", isHighestBidder: false }} />);

    expect(await form.findByText("입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자가 아니었습니다.")).toBeVisible();
  });

  it("reuses a key after a lost receipt but allocates a new key after successful receipt", async () => {
    const post = vi.fn()
      .mockRejectedValueOnce(new TypeError("response lost"))
      .mockResolvedValueOnce({ bidRequestId: "request-1", status: "RECEIVED" })
      .mockResolvedValueOnce({ bidRequestId: "request-2", status: "RECEIVED" });
    const client: ApiClient = { get: async <T,>() => ({} as T), post };
    const { container, rerender } = render(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={client} />);
    const form = within(container);
    const submit = () => submitBid(form);
    const key = (index: number) => post.mock.calls[index]?.[2]["Idempotency-Key"];

    fireEvent.change(form.getByLabelText("입찰 금액"), { target: { value: "12000" } });
    submit();
    expect(await form.findByRole("alert")).toBeVisible();
    rerender(<BidRequestForm auctionId="auction-1" actorId="local-bidder" client={client}
      settlement={{ bidRequestId: "request-1", decision: "ACCEPTED", isHighestBidder: true }} />);
    submit();
    expect(await form.findByText(/입찰이 승인되었습니다/)).toBeVisible();
    expect(key(0)).toBeTruthy();
    expect(key(1)).toBe(key(0));

    submit();
    expect(await form.findByText(/요청 번호: request-2/)).toBeVisible();
    expect(key(2)).toBeTruthy();
    expect(key(2)).not.toBe(key(0));
  });

  it("reviews the private automatic limit without posting, then posts only once after confirmation", async () => {
    const post = vi.fn().mockImplementationOnce(() => new Promise(() => {}));
    render(<BidRequestForm auctionId="auction-1" actorId="bidder" client={{ get: vi.fn(), post }} />);
    const amount = screen.getByLabelText("입찰 금액");
    fireEvent.change(amount, { target: { value: "9" } });
    fireEvent.click(screen.getByRole("button", { name: "입찰 내용 확인" }));
    expect(amount).toHaveAccessibleDescription(/10원 이상/);
    expect(amount).toHaveFocus();
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("입찰 방식"), { target: { value: "AUTO_MAX" } });
    fireEvent.change(amount, { target: { value: "35000" } });
    fireEvent.click(screen.getByRole("button", { name: "입찰 내용 확인" }));
    expect(screen.getByRole("region", { name: "제출할 입찰" })).toHaveTextContent("자동 입찰 최대가");
    expect(screen.getByRole("region", { name: "제출할 입찰" })).toHaveTextContent("35,000원");
    expect(post).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "수정하기" }));
    expect(amount).toHaveValue("35000");
    fireEvent.change(amount, { target: { value: "36000" } });
    submitBid(screen);
    fireEvent.submit(screen.getByRole("form", { name: "입찰 요청" }));
    expect(post).toHaveBeenCalledOnce();
    expect(post.mock.calls[0]?.[1]).toEqual({ bidKind: "AUTO_MAX", amount: 36000 });
    expect(screen.getByRole("button", { name: "요청 보내는 중…" })).toBeDisabled();
  });
});
