import { useCallback, useEffect, useReducer, useRef, useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
import { bidRequestReducer, createBidRequestState, parseBidAmount, recoveredBidSettlement, type BidSettlement, type BidKind } from "../../features/bid-request/bid-request-state";
import { ApiError, type ApiClient } from "../../shared/api/api-client";
import { WON_AMOUNT_MESSAGE } from "../../shared/won-amount";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";
import { readBidReceipt, saveBidReceipt } from "../../features/bid-request/bid-receipt";

type BidResponse = Readonly<{ bidRequestId: string; status: "RECEIVED" }>;
export type BidRequestFormProps = Readonly<{ auctionId: string; client: ApiClient; settlement?: BidSettlement; bidUnavailable?: boolean;
  reconnecting?: boolean; receiptSlot?: string; readOnly?: boolean }>;

const kinds = { DIRECT: "직접 입찰", AUTO_MAX: "자동 입찰 최대가" } satisfies Record<BidKind, string>;
const rejectionReasons: Readonly<Record<string, string>> = {
  BID_TOO_LOW: "입찰 금액이 낮습니다. 현재가를 확인해 주세요.",
  SELF_BID: "이미 최고 입찰자입니다.",
  AUCTION_NOT_STARTED: "아직 시작하지 않은 경매입니다.",
  AUCTION_ENDED: "이미 마감된 경매입니다.",
  NOT_ACTIVE: "현재 입찰할 수 없는 경매입니다.",
};

export function BidRequestForm({ auctionId, client, settlement, bidUnavailable, reconnecting, receiptSlot, readOnly }: BidRequestFormProps) {
  const [initial] = useState(() => readBidReceipt(receiptSlot));
  const [state, dispatch] = useReducer(bidRequestReducer, initial, (saved) => {
    const empty = createBidRequestState();
    return saved?.bidRequestId ? bidRequestReducer(empty, { type: "RECEIVED", bidRequestId: saved.bidRequestId })
      : saved ? bidRequestReducer(empty, { type: "FAILED" }) : empty;
  });
  const receipt = useRef(initial);
  const restoring = useRef(!!initial);
  const preserveUnknownKey = useRef(!!initial && !initial.bidRequestId);
  const idempotencyKey = useRef(preserveUnknownKey.current ? initial?.key : undefined);
  const mounted = useRef(false);
  const inFlight = useRef(false);
  const [ownAuctionDenied, setOwnAuctionDenied] = useState(false);
  const [memberDenied, setMemberDenied] = useState<string>();
  const [storageFailed, setStorageFailed] = useState(false);
  const amountInput = useRef<HTMLInputElement>(null);
  const reviewHeading = useRef<HTMLHeadingElement>(null);
  const refocusAmount = useRef(false);
  const restoreOnReconnect = useRef(false);
  const lookingUp = useRef(new Set<string>());
  const [failedLookup, setFailedLookup] = useState<string>();
  const pendingId = state.mode === "RECEIVED" ? state.bidRequestId : undefined;
  const reviewing = state.mode === "REVIEW";
  const submitting = state.mode === "SUBMITTING";
  const amount = parseBidAmount(state.amount);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  useEffect(() => { if (settlement) dispatch({ type: "SETTLED", settlement }); }, [settlement]);
  const checkResult = useCallback(async () => {
    const entry = receipt.current;
    if (!entry || lookingUp.current.has(entry.key)) return;
    lookingUp.current.add(entry.key);
    setFailedLookup(undefined);
    try {
      const body = entry.bidRequestId
        ? await client.get<{ bidRequestId?: string; auctionId?: string; status?: string }>("/api/v1/bid-requests/" + encodeURIComponent(entry.bidRequestId))
        : await client.get<{ bidRequestId?: string; auctionId?: string; status?: string }>(
          "/api/v1/me/auctions/" + encodeURIComponent(auctionId) + "/bid-request", { "Idempotency-Key": entry.key });
      if (!mounted.current || receipt.current !== entry || body?.auctionId !== auctionId || !body.bidRequestId
        || (entry.bidRequestId && body.bidRequestId !== entry.bidRequestId)) return;
      const result = recoveredBidSettlement(body, auctionId, body.bidRequestId);
      if (!entry.bidRequestId && (result || body.status === "RECEIVED")) {
        receipt.current = { key: entry.key, bidRequestId: body.bidRequestId };
        saveBidReceipt(receiptSlot, receipt.current);
        idempotencyKey.current = undefined;
        preserveUnknownKey.current = false;
        dispatch({ type: "RECEIVED", bidRequestId: body.bidRequestId });
      }
      if (result) dispatch({ type: "RESULT_RECOVERED", settlement: result });
    } catch {
      if (mounted.current && receipt.current === entry) setFailedLookup(entry.bidRequestId ?? entry.key);
    } finally {
      lookingUp.current.delete(entry.key);
    }
  }, [auctionId, client, receiptSlot]);
  useEffect(() => {
    if (restoring.current || readOnly) {
      restoring.current = false;
      if (readOnly && receipt.current?.bidRequestId) dispatch({ type: "RECEIVED", bidRequestId: receipt.current.bidRequestId });
      void checkResult();
    }
  }, [checkResult, readOnly]);
  useEffect(() => {
    if (reconnecting) restoreOnReconnect.current = true;
    else if (pendingId && restoreOnReconnect.current) {
      restoreOnReconnect.current = false;
      void checkResult();
    }
  }, [checkResult, pendingId, reconnecting]);
  useEffect(() => {
    if (state.mode === "REVIEW") reviewHeading.current?.focus();
    else if (state.mode === "INVALID" || refocusAmount.current) {
      refocusAmount.current = false;
      amountInput.current?.focus();
    }
  }, [state.mode]);

  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (inFlight.current || bidUnavailable || readOnly) return;
    if (!reviewing || amount === undefined) {
      dispatch({ type: "REVIEW_REQUESTED" });
      if (state.mode === "INVALID") amountInput.current?.focus();
      return;
    }
    setOwnAuctionDenied(false);
    setMemberDenied(undefined);
    const retry = idempotencyKey.current !== undefined;
    const key = idempotencyKey.current ??= globalThis.crypto.randomUUID();
    const entry = { key };
    if (!saveBidReceipt(receiptSlot, entry)) {
      setStorageFailed(true);
      dispatch({ type: "FAILED" });
      return;
    }
    setStorageFailed(false);
    setFailedLookup(undefined);
    receipt.current = entry;
    inFlight.current = true;
    dispatch({ type: "SUBMIT_REQUESTED", retry });
    void client.post<BidResponse>(`/api/v1/auctions/${encodeURIComponent(auctionId)}/bid-requests`, { bidKind: state.kind, amount }, {
      "Idempotency-Key": key,
    }).then((response) => {
      if (!mounted.current || receipt.current !== entry) return;
      idempotencyKey.current = undefined;
      preserveUnknownKey.current = false;
      receipt.current = { key, bidRequestId: response.bidRequestId };
      saveBidReceipt(receiptSlot, receipt.current);
      dispatch({ type: "RECEIVED", bidRequestId: response.bidRequestId });
    })
      .catch((error: unknown) => {
        if (!mounted.current || receipt.current !== entry) return;
        const code = error instanceof ApiError ? error.code : undefined;
        setOwnAuctionDenied(code === "OWN_AUCTION_BID_FORBIDDEN");
        if (code === "PROFILE_REQUIRED" || code === "ACCOUNT_INACTIVE") setMemberDenied(code);
        dispatch({ type: code === "INVALID_WON_AMOUNT" ? "INVALID_AMOUNT" : "FAILED" });
        if (retry && error instanceof ApiError && error.status === 409) void checkResult();
      })
      .finally(() => { inFlight.current = false; });
  };
  const reason = state.settlement?.reason;
  const rejection = reason && Object.hasOwn(rejectionReasons, reason) ? rejectionReasons[reason] : "";
  const requestStatus = (state.mode === "RECEIVED" || state.mode === "SETTLED" || state.mode === "ERROR"
    || (readOnly && receipt.current)) && <section className="auction-result" aria-labelledby="bid-request-status-title">
      <h3 id="bid-request-status-title">내 입찰 요청 상태</h3>
      {state.mode === "RECEIVED" &&
        <StatusMessage kind="loading">{`입찰 요청을 접수했습니다. 요청 번호: ${state.bidRequestId} · 아직 입찰 결과가 확정되지 않았어요.`}</StatusMessage>}
      {state.mode === "SETTLED" && state.settlement?.decision === "ACCEPTED" &&
        <StatusMessage kind="success">{"입찰이 승인되었습니다." + (state.settlement.isHighestBidder === true ? " 이 요청 처리 당시 최고 입찰자였습니다."
          : state.settlement.isHighestBidder === false ? " 이 요청 처리 당시 최고 입찰자가 아니었습니다." : "")}</StatusMessage>}
      {state.mode === "SETTLED" && state.settlement?.decision === "REJECTED" &&
        <StatusMessage kind="error">{`입찰이 거절되었습니다.${rejection ? ` ${rejection}` : ""}`}</StatusMessage>}
      {state.mode === "ERROR" && memberDenied === "PROFILE_REQUIRED" &&
        <p role="alert">입찰하려면 <Link to={{ pathname: "/me/settings", search: new URLSearchParams({ returnTo: `/auctions/${encodeURIComponent(auctionId)}` }).toString() }}>마이페이지에서 프로필을 등록</Link>하세요.</p>}
      {state.mode === "ERROR" && memberDenied === "ACCOUNT_INACTIVE" &&
        <StatusMessage kind="error">탈퇴 중이거나 탈퇴한 계정은 입찰할 수 없습니다.</StatusMessage>}
      {!memberDenied && (state.mode === "ERROR" || (readOnly && state.mode === "SUBMITTING")) &&
        <StatusMessage kind="error">{storageFailed ? "이 탭에 입찰 요청 번호를 보관할 수 없어 요청을 보내지 않았어요."
          : ownAuctionDenied ? "본인이 등록한 경매에는 입찰할 수 없습니다."
            : readOnly ? "입찰 요청의 접수 여부를 확인하지 못했어요."
              : "입찰 요청의 접수 여부를 확인하지 못했어요. 같은 내용으로 다시 시도할 수 있습니다."}</StatusMessage>}
      {(state.mode === "RECEIVED" || state.mode === "ERROR" || (readOnly && state.mode !== "SETTLED"))
        && receipt.current && !ownAuctionDenied && !storageFailed && <>
          {failedLookup && failedLookup === (receipt.current.bidRequestId ?? receipt.current.key)
            && <StatusMessage kind="error">결과를 다시 확인하지 못했어요.</StatusMessage>}
          <Button variant="secondary" size="sm" onClick={() => void checkResult()}>내 입찰 결과 확인</Button>
        </>}
    </section>;
  if (readOnly) return requestStatus || null;
  return <form className="bid-request-form" onSubmit={submit} aria-label="입찰 요청" noValidate>
    <fieldset className="bid-request-form__fields" disabled={reviewing || submitting || bidUnavailable}>
      <legend>입찰하기</legend>
      <Field id="bid-kind" label="입찰 방식">
        {control => <select {...control} value={state.kind} onChange={event => {
          if (!preserveUnknownKey.current) idempotencyKey.current = undefined;
          dispatch({ type: "KIND_CHANGED", kind: event.target.value as BidKind });
        }}>
          {Object.entries(kinds).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select>}
      </Field>
      <Field id="bid-amount" label="입찰 금액" error={state.mode === "INVALID" ? WON_AMOUNT_MESSAGE : undefined}
        description={state.kind === "AUTO_MAX" ? `자동 입찰에 사용할 최대 한도예요. ${state.mode !== "INVALID" ? WON_AMOUNT_MESSAGE : ""}`
          : state.mode !== "INVALID" ? WON_AMOUNT_MESSAGE : undefined}>
        {control => <input {...control} ref={amountInput} inputMode="numeric" value={state.amount} onChange={event => {
          if (!preserveUnknownKey.current) idempotencyKey.current = undefined;
          dispatch({ type: "AMOUNT_CHANGED", amount: event.target.value });
        }} />}
      </Field>
    </fieldset>
    {(reviewing || submitting) && <section className="bid-request-form__review" aria-labelledby="bid-review-title">
      <h3 id="bid-review-title" tabIndex={-1} ref={reviewHeading}>제출할 입찰</h3>
      <p>{kinds[state.kind]} · <strong>{amount?.toLocaleString("ko-KR")}원</strong></p>
      <p>{state.kind === "AUTO_MAX" ? "입력한 한도와 실제 현재가는 다를 수 있어요." : "입력한 금액 그대로 직접 입찰을 요청해요."}</p>
    </section>}
    {requestStatus}
    <div className="bid-request-form__buttons">
      {reviewing && <Button variant="secondary" onClick={() => { refocusAmount.current = true; dispatch({ type: "REVIEW_CANCELLED" }); }}>수정하기</Button>}
      <Button type="submit" disabled={bidUnavailable} pendingLabel={submitting ? "요청 보내는 중…" : undefined}>{reviewing ? "입찰 요청" : "입찰 내용 확인"}</Button>
    </div>
  </form>;
}
