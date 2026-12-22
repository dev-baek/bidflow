import { useEffect, useMemo, useState, type FormEvent, type ReactNode } from "react";
import { Link, useNavigate } from "react-router-dom";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";
import { MAX_WON_AMOUNT, MIN_WON_AMOUNT, parseWonAmount, WON_AMOUNT_MESSAGE } from "../../shared/won-amount";
import { ListingCreatePage } from "../listing-create/ListingCreatePage";
import type { ListingProductSeed } from "../../features/listing-form/listing-form-state";

type Details = { title: string; startingPrice: number; startsAt: string; endsAt: string; version: number; editable: boolean };
type Props = Readonly<{ apiBaseUrl: string; access: AccessTokenSource; auctionId: string }>;
type View<T> = { status: "loading" } | { status: "error"; message: string; retry: boolean } | { status: "ready"; data: T };

export function useSellerAuctionData<T>({ apiBaseUrl, access, auctionId }: Props, suffix = "") {
  const [revision, setRevision] = useState(0);
  const [view, setView] = useState<View<T>>({ status: "loading" });
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [apiBaseUrl, access]);
  const endpoint = joinApiUrl(apiBaseUrl, "/api/v1/me/sales/" + encodeURIComponent(auctionId));

  useEffect(() => {
    const abort = new AbortController();
    void (async () => {
      try {
        const response = await send(endpoint + suffix, { signal: abort.signal });
        if (response.status === 404 || response.status === 400 || response.status === 409) {
          if (!abort.signal.aborted) setView({ status: "error", retry: false, message: suffix
            ? "재등록할 수 있는 유찰 경매를 찾지 못했습니다." : "관리할 경매를 찾지 못했습니다." });
          return;
        }
        if (!response.ok) throw new Error("Seller auction request failed");
        const data: T = await response.json();
        if (!abort.signal.aborted) setView({ status: "ready", data });
      } catch {
        if (!abort.signal.aborted) setView({ status: "error", retry: true, message: "경매 정보를 불러오지 못했습니다." });
      }
    })();
    return () => abort.abort();
  }, [endpoint, revision, send, suffix]);

  return { view, send, endpoint, reload: () => {
    setView({ status: "loading" });
    setRevision(value => value + 1);
  } };
}

export function SellerPanel({ heading, children }: Readonly<{ heading: string; children: ReactNode }>) {
  return <section className="auction-history seller-auction" aria-labelledby="seller-auction-title">
    <Link className="seller-auction__back" to="/me/sales">← 내 판매</Link>
    <h2 id="seller-auction-title">{heading}</h2>
    {children}
  </section>;
}

export function RequestStatus({ view, reload }: Readonly<{ view: Exclude<View<unknown>, { status: "ready" }>; reload: () => void }>) {
  return view.status === "loading"
    ? <StatusMessage kind="loading">경매 정보를 불러오는 중입니다.</StatusMessage>
    : <><StatusMessage kind="error">{view.message}</StatusMessage>
      {view.retry && <Button variant="secondary" onClick={reload}>다시 시도</Button>}</>;
}

export function SellerAuctionPage(props: Props) {
  const query = useSellerAuctionData<Details>(props);
  return <SellerPanel heading="경매 수정·취소">
    {query.view.status === "ready" && query.view.data.editable && <Link className="ui-button ui-button--secondary"
      to={`/me/sales/${encodeURIComponent(props.auctionId)}/product`}>상품 설명·사진 편집</Link>}
    {query.view.status === "ready"
      ? <TermsForm details={query.view.data} send={query.send} endpoint={query.endpoint} reload={query.reload} />
      : <RequestStatus view={query.view} reload={query.reload} />}
  </SellerPanel>;
}

export function SellerAuctionRelistPage(props: Props) {
  const query = useSellerAuctionData<ListingProductSeed & { imageIds?: string[] }>(props, "/relist");
  return query.view.status === "ready"
    ? <ListingCreatePage apiBaseUrl={props.apiBaseUrl} cognitoAccess={props.access} relist={query.view.data}
      sourcePhotos={{ auctionId: props.auctionId, imageIds: query.view.data.imageIds ?? [] }} />
    : <main className="ui-page ui-page--form"><SellerPanel heading="유찰 경매 재등록">
      <RequestStatus view={query.view} reload={query.reload} />
    </SellerPanel></main>;
}

const notices: Readonly<Record<string, string>> = {
  AUCTION_NOT_EDITABLE: "이 경매는 시작 시각이 지났거나 이미 취소되었습니다.",
  AUCTION_VERSION_MISMATCH: "경매 정보가 변경되었습니다. 최신 정보를 불러온 뒤 다시 시도하세요.",
  INVALID_AUCTION_TERMS: "시작은 최소 10분 뒤로 지정하고, 경매 기간은 10분 이상 14일 이내로 입력하세요.",
  INVALID_WON_AMOUNT: WON_AMOUNT_MESSAGE,
  PROFILE_REQUIRED: "판매를 관리하려면 프로필을 등록해야 합니다.",
};

function TermsForm({ details, send, endpoint, reload }: Readonly<{
  details: Details; send: typeof fetch; endpoint: string; reload: () => void;
}>) {
  const navigate = useNavigate();
  const [price, setPrice] = useState(String(details.startingPrice));
  const [start, setStart] = useState(details.startsAt.slice(0, 16));
  const [end, setEnd] = useState(details.endsAt.slice(0, 16));
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();
  const stale = error === "AUCTION_VERSION_MISMATCH" || error === "AUCTION_NOT_EDITABLE";
  const editable = details.editable && !stale;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!editable || busy) return;
    const startingPrice = parseWonAmount(price);
    if (!confirm && startingPrice === undefined) {
      setError("INVALID_WON_AMOUNT");
      return;
    }
    setBusy(true);
    setError(undefined);
    try {
      const response = await send(endpoint + (confirm ? "/cancel" : ""), {
        method: "PATCH",
        headers: { "Content-Type": "application/json", Accept: "application/json" },
        body: JSON.stringify(confirm ? { version: details.version } : {
          version: details.version, startingPrice,
          startsAt: start === details.startsAt.slice(0, 16) ? details.startsAt : start + ":00Z",
          endsAt: end === details.endsAt.slice(0, 16) ? details.endsAt : end + ":00Z",
        }),
      });
      if (response.ok) {
        navigate("/me/sales?state=" + (confirm ? "CANCELLED" : "SCHEDULED"));
        return;
      }
      const body = await response.json();
      setError(typeof body.code === "string" ? body.code : "UNKNOWN");
    } catch {
      setError("UNKNOWN");
    } finally {
      setBusy(false);
    }
  }

  return <>
    <p className="seller-auction__product">{details.title}</p>
    {!details.editable && <StatusMessage kind="warning">경매가 시작되었거나 이미 취소되어 변경할 수 없습니다.</StatusMessage>}
    {error && <StatusMessage kind="error">{(Object.hasOwn(notices, error) ? notices[error] : undefined) ?? "변경을 확인하지 못했습니다. 다시 시도해 주세요."}</StatusMessage>}
    {stale && <Button variant="secondary" onClick={reload}>최신 정보 불러오기</Button>}
    {editable && <form className="seller-auction__form" onSubmit={submit}>
      {confirm ? <>
        <StatusMessage kind="warning">이 경매를 취소할까요? 취소한 경매는 다시 시작할 수 없으며 판매 이력에 남습니다.</StatusMessage>
        <div className="seller-auction__actions">
          <Button variant="secondary" disabled={busy} onClick={() => { setError(undefined); setConfirm(false); }}>돌아가기</Button>
          <Button type="submit" disabled={busy}>경매 취소 확인</Button>
        </div>
      </> : <>
        <fieldset className="listing-create-fields" disabled={busy}>
          <Field id="seller-start-price" label="시작가 (원)" description={WON_AMOUNT_MESSAGE}>
            {control => <input {...control} required type="number" min={MIN_WON_AMOUNT} max={MAX_WON_AMOUNT} step={1} value={price} onChange={event => setPrice(event.target.value)} />}
          </Field>
          <div className="listing-create-pair">
            <Field id="seller-starts-at" label="시작 시각 (UTC)">
              {control => <input {...control} required type="datetime-local" value={start} onChange={event => setStart(event.target.value)} />}
            </Field>
            <Field id="seller-ends-at" label="마감 시각 (UTC)">
              {control => <input {...control} required type="datetime-local" value={end} onChange={event => setEnd(event.target.value)} />}
            </Field>
          </div>
        </fieldset>
        <div className="seller-auction__actions">
          <Button variant="secondary" disabled={busy} onClick={() => { setError(undefined); setConfirm(true); }}>경매 취소</Button>
          <Button type="submit" disabled={busy}>변경 저장</Button>
        </div>
      </>}
    </form>}
  </>;
}
