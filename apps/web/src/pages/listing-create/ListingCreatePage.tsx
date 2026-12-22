import { useEffect, useMemo, useReducer, useRef, useState, type ChangeEvent, type FormEvent } from "react";
import { Link } from "react-router-dom";
import {
  createRelistFormState,
  listingImageAccept,
  listingImageLimit,
  listingFormReducer,
  type ListingField,
  type ListingImage,
  type ListingProductSeed,
  validateListingDraft,
  validatePhotoSelection,
} from "../../features/listing-form/listing-form-state";
import { ApiError, createApiClient, createProtectedApiClient, joinApiUrl, type AccessTokenSource, type ApiClient } from "../../shared/api/api-client";
import { useListingRegistration } from "../../features/listing-form/use-listing-registration";
import { MAX_WON_AMOUNT, MIN_WON_AMOUNT, WON_AMOUNT_MESSAGE } from "../../shared/won-amount";
import { Button } from "../../shared/ui/Button";
import { StatusMessage } from "../../shared/ui/Feedback";
import { Field } from "../../shared/ui/Field";
import { PageLayout } from "../../shared/ui/PageLayout";
import { conditionGrades } from "../../shared/product-condition";

export type ListingCreatePageProps = Readonly<{
  now?: () => Date;
  apiBaseUrl?: string;
  cognitoAccess?: AccessTokenSource;
  client?: ApiClient;
  upload?: typeof fetch;
  relist?: ListingProductSeed;
  sourcePhotos?: { auctionId: string; imageIds: string[] };
}>;

type PresignedUpload = Readonly<{ uploadId: string; objectKey: string; uploadUrl: string; requiredHeaders: Record<string, string> }>;

const categories = [
  ["DIGITAL", "디지털·가전"],
  ["FASHION", "패션"],
  ["HOBBY", "취미·컬렉션"],
  ["LIVING", "생활·가구"],
] as const;

const photoStatuses = {
  PENDING: "업로드 대기",
  UPLOADING: "업로드 중",
  UPLOADED: "업로드 완료",
  FAILED: "업로드 실패",
} satisfies Record<ListingImage["status"], string>;

export function ListingCreatePage(props: ListingCreatePageProps) {
  return <ListingCreateForm key={JSON.stringify([props.apiBaseUrl, Boolean(props.cognitoAccess)])} {...props} />;
}

function ListingCreateForm({ now = () => new Date(), apiBaseUrl = "", cognitoAccess, client, upload = fetch, relist, sourcePhotos }: ListingCreatePageProps) {
  const [state, dispatch] = useReducer(
    listingFormReducer,
    undefined,
    () => createRelistFormState(relist),
  );
  const form = useRef<HTMLFormElement>(null);
  const files = useRef(new Map<string, File>());
  const [selectionError, setSelectionError] = useState<string>();
  const [uploadDenied, setUploadDenied] = useState<string>();
  const defaultClient = useMemo(() => cognitoAccess ? createProtectedApiClient(apiBaseUrl, fetch, cognitoAccess)
    : createApiClient(apiBaseUrl, fetch), [apiBaseUrl, cognitoAccess]);
  const resolvedClient = client ?? defaultClient;
  const registration = useListingRegistration(apiBaseUrl, cognitoAccess);
  const { view, actions } = registration;

  const changeField = (field: Exclude<ListingField, "images">) => (event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>) => {
    dispatch({ type: "FIELD_CHANGED", field, value: event.target.value });
  };

  const selectImages = (event: ChangeEvent<HTMLInputElement>) => {
    const selected = Array.from(event.currentTarget.files ?? []);
    event.currentTarget.value = "";
    if (selected.length === 0) return;
    const error = validatePhotoSelection(selected, state.draft.images.length);
    setSelectionError(error);
    if (error) return;

    const images: ListingImage[] = selected.map((file) => {
      const localId = crypto.randomUUID();
      files.current.set(localId, file);
      return { localId, fileName: file.name, contentType: file.type, size: file.size, status: "PENDING" };
    });
    dispatch({ type: "IMAGES_SELECTED", images });
    if (cognitoAccess) images.forEach((image) => void uploadImage(image.localId));
  };

  const removePhoto = (localId: string) => {
    files.current.delete(localId);
    setSelectionError(undefined);
    dispatch({ type: "IMAGE_REMOVED", localId });
  };
  const formLocked = !actions.canEdit;
  const photosError = selectionError ?? state.errors.images;

  useEffect(() => {
    if (state.mode === "VALIDATION_ERROR") {
      form.current?.querySelector<HTMLElement>('[aria-invalid="true"]:not(:disabled)')?.focus();
    }
  }, [state.mode, state.errors]);
  useEffect(() => {
    if (view.notice === "INVALID_AMOUNT") dispatch({ type: "VALIDATION_FAILED", errors: { startingPrice: WON_AMOUNT_MESSAGE } });
  }, [view.notice]);

  const uploadImage = async (localId: string) => {
    const file = files.current.get(localId);
    if (!file) return;
    dispatch({ type: "IMAGE_UPLOAD_STARTED", localId });
    try {
      if (!cognitoAccess) throw new Error("Authentication required");
      const presigned = await resolvedClient.post<PresignedUpload>("/api/v1/uploads/presign", { contentType: file.type, contentLength: file.size });
      setUploadDenied(undefined);
      try {
        if (!cognitoAccess.token()) throw new Error("session ended");
        const headers = new Headers(presigned.requiredHeaders);
        headers.delete("Authorization");
        headers.delete("X-Actor-Id");
        const response = await upload(presigned.uploadUrl, { method: "PUT", headers, body: file, credentials: "omit" });
        if (!response.ok) throw new Error("upload failed");
        dispatch({ type: "IMAGE_UPLOAD_COMPLETED", localId, uploadId: presigned.uploadId, objectKey: presigned.objectKey });
      } catch { dispatch({ type: "IMAGE_UPLOAD_FAILED", localId, errorCode: "OBJECT_UPLOAD_FAILED" }); }
    } catch (error) {
      if (error instanceof ApiError && (error.code === "PROFILE_REQUIRED" || error.code === "ACCOUNT_INACTIVE")) {
        setUploadDenied(error.code);
      }
      dispatch({ type: "IMAGE_UPLOAD_FAILED", localId, errorCode: "PRESIGN_FAILED" });
    }
  };

  async function importPhoto(imageId: string) {
    if (!sourcePhotos || formLocked || state.draft.images.length >= listingImageLimit) return;
    const localId = imageId;
    const source = encodeURIComponent(sourcePhotos.auctionId);
    const image = encodeURIComponent(imageId);
    setSelectionError(undefined);
    dispatch({ type: "IMAGES_SELECTED", images: [{
      localId, fileName: "이전 경매 사진", contentType: "", size: 0, status: "UPLOADING",
      sourceUrl: joinApiUrl(apiBaseUrl, `/api/v1/auctions/${source}/images/${image}`),
    }] });
    try {
      const { uploadId } = await resolvedClient.post<{ uploadId: string }>(
        `/api/v1/me/sales/${source}/relist/images/${image}`, {});
      dispatch({ type: "IMAGE_UPLOAD_COMPLETED", localId, uploadId });
    } catch {
      dispatch({ type: "IMAGE_REMOVED", localId });
      setSelectionError("기존 사진을 가져오지 못했습니다. 다시 시도하세요.");
    }
  }

  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (formLocked) return;
    const currentNow = now();
    const errors = validateListingDraft(state.draft, currentNow);
    if (Object.keys(errors).length > 0) {
      dispatch({ type: "VALIDATION_FAILED", errors });
      return;
    }
    registration.start({
      title: state.draft.title, description: state.draft.description, categoryId: state.draft.categoryId,
      conditionGrade: state.draft.conditionGrade, startingPrice: Number(state.draft.startingPrice),
      startsAt: `${state.draft.startsAt}:00Z`, endsAt: `${state.draft.endsAt}:00Z`,
      images: state.draft.images.map((image) => ({ uploadId: image.uploadId })),
    });
  };

  return (
    <PageLayout width="form">
      <form className="listing-create-form" ref={form} noValidate onSubmit={submit} aria-labelledby="listing-create-title">
        <h1 id="listing-create-title">{relist ? "유찰 경매 재등록" : "상품 등록"}</h1>
        {relist && <StatusMessage kind="warning">기존 유찰 경매는 판매 이력에 남습니다. 이전 사진을 가져오거나 새 사진을 추가하고, 시작가와 일정을 입력해 주세요.</StatusMessage>}

        <section className="listing-create-section" aria-labelledby="listing-photos-title">
          <div className="listing-create-heading">
            <h2 id="listing-photos-title">상품 사진</h2>
            <p>첫 번째 사진이 검색 결과의 대표 사진으로 표시돼요.</p>
          </div>
          <div>
            <p id="listing-photos-help" className="listing-photos-help">JPEG·PNG·WebP, 각 10 MiB 이하 · {state.draft.images.length}/{listingImageLimit}장</p>
            {photosError && <p id="listing-photos-error" className="ui-field__error" role="alert">{photosError}</p>}
            {!!sourcePhotos?.imageIds.length && <div className="listing-source-photos">
              <h3>이전 경매 사진</h3>
              <ul className="listing-photo-grid" aria-label="이전 경매 사진">
                {sourcePhotos.imageIds.map((id, index) => {
                  const selected = state.draft.images.some(image => image.localId === id);
                  const path = `/api/v1/auctions/${encodeURIComponent(sourcePhotos.auctionId)}/images/${encodeURIComponent(id)}`;
                  return <li className="listing-photo" key={id}>
                    <div className="listing-photo-media"><img src={joinApiUrl(apiBaseUrl, path)} alt={`이전 사진 ${index + 1}`} /></div>
                    <Button variant="secondary" size="sm" disabled={selected || formLocked || state.draft.images.length >= listingImageLimit}
                      onClick={() => void importPhoto(id)} aria-label={`이전 사진 ${index + 1} 가져오기`}>
                      {selected ? "추가됨" : "가져오기"}
                    </Button>
                  </li>;
                })}
              </ul>
            </div>}
            <ul className="listing-photo-grid" role="list" aria-label="출품 사진">
              <li className="listing-photo-picker">
                <label htmlFor="listing-images">사진 추가<span aria-hidden="true" /></label>
                <input id="listing-images" type="file" accept={listingImageAccept} multiple onChange={selectImages}
                  disabled={formLocked || state.draft.images.length >= listingImageLimit}
                  aria-invalid={Boolean(photosError)} aria-describedby={photosError ? "listing-photos-help listing-photos-error" : "listing-photos-help"} />
              </li>
              {state.draft.images.map((image, index) => (
                <li className="listing-photo" key={image.localId}>
                  <div className="listing-photo-media">
                    {image.sourceUrl ? <img src={image.sourceUrl} alt="" /> : <PhotoPreview file={files.current.get(image.localId)} />}
                    {index === 0 && <span className="listing-photo-cover">대표 사진</span>}
                  </div>
                  <p className="listing-photo-name">{image.fileName}</p>
                  <p data-status={image.status} className="listing-photo-status" aria-live="polite">{photoStatuses[image.status]}</p>
                  {image.status === "FAILED" && (
                    <Button variant="secondary" disabled={formLocked} aria-label={`${image.fileName} 다시 시도`}
                      onClick={() => void uploadImage(image.localId)}>다시 시도</Button>
                  )}
                  <Button variant="ghost" disabled={formLocked || image.status === "UPLOADING"}
                    aria-label={`${image.fileName} 삭제`} onClick={() => removePhoto(image.localId)}>삭제</Button>
                </li>
              ))}
            </ul>
          </div>
        </section>

        <section className="listing-create-section" aria-labelledby="listing-product-title">
          <div className="listing-create-heading">
            <h2 id="listing-product-title">상품 정보</h2>
            <p>상품명과 상태를 입력하고, 구매자에게 구성품이나 사용감을 알려주세요.</p>
          </div>
          <fieldset className="listing-create-fields" disabled={formLocked} aria-labelledby="listing-product-title">
            <Field id="listing-title" label="상품 제목" error={state.errors.title}>
              {(control) => <input {...control} value={state.draft.title} onChange={changeField("title")} />}
            </Field>
            <div className="listing-create-pair">
              <Field id="listing-category" label="카테고리" error={state.errors.categoryId}>
                {(control) => <select {...control} value={state.draft.categoryId} onChange={changeField("categoryId")}>
                  <option value="">선택하세요</option>
                  {categories.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select>}
              </Field>
              <Field id="listing-condition" label="상품 상태" error={state.errors.conditionGrade}>
                {(control) => <select {...control} value={state.draft.conditionGrade} onChange={changeField("conditionGrade")}>
                  <option value="">선택하세요</option>
                  {conditionGrades.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select>}
              </Field>
            </div>
            <Field id="listing-description" label="상품 설명" error={state.errors.description}>
              {(control) => <textarea {...control} value={state.draft.description} onChange={changeField("description")} rows={3} />}
            </Field>
          </fieldset>
        </section>

        <section className="listing-create-section" aria-labelledby="listing-schedule-title">
          <div className="listing-create-heading">
            <h2 id="listing-schedule-title">경매 조건</h2>
            <p id="listing-schedule-help">시작과 마감의 날짜와 시·분을 UTC 기준으로 입력하세요.</p>
          </div>
          <fieldset className="listing-create-fields" disabled={formLocked} aria-labelledby="listing-schedule-title" aria-describedby="listing-schedule-help">
            <Field id="listing-starting-price" label="시작가 (원)" error={state.errors.startingPrice} description={state.errors.startingPrice ? undefined : WON_AMOUNT_MESSAGE}>
              {(control) => <input {...control} type="number" min={MIN_WON_AMOUNT} max={MAX_WON_AMOUNT} step="1" value={state.draft.startingPrice} onChange={changeField("startingPrice")} />}
            </Field>
            <div className="listing-create-pair">
              <Field id="listing-starts-at" label="시작 시각 (UTC)" error={state.errors.startsAt}>
                {(control) => <input {...control} type="datetime-local" step={60} value={state.draft.startsAt} onChange={changeField("startsAt")} />}
              </Field>
              <Field id="listing-ends-at" label="마감 시각 (UTC)" error={state.errors.endsAt}>
                {(control) => <input {...control} type="datetime-local" step={60} value={state.draft.endsAt} onChange={changeField("endsAt")} />}
              </Field>
            </div>
          </fieldset>
        </section>

        <div className="listing-create-actions">
          {(view.notice === "PROFILE_REQUIRED" || uploadDenied === "PROFILE_REQUIRED") &&
            <p role="alert">상품을 등록하려면 <Link to="/me/settings?returnTo=%2Flistings%2Fnew">마이페이지에서 프로필을 등록</Link>하세요.</p>}
          {(view.notice === "ACCOUNT_INACTIVE" || uploadDenied === "ACCOUNT_INACTIVE") &&
            <StatusMessage kind="error">탈퇴 중이거나 탈퇴한 계정은 상품을 등록할 수 없습니다.</StatusMessage>}
          {view.notice === "STORAGE" && <StatusMessage kind="error">등록 키를 저장할 수 없어요. 브라우저 저장 설정을 확인하고 다시 열어주세요.</StatusMessage>}
          {view.notice === "INVALID_INPUT" && <StatusMessage kind="error">상품 정보와 사진을 확인하고 다시 등록하세요.</StatusMessage>}
          {actions.continuing && <StatusMessage kind="warning">
            같은 등록을 이어서 입력하고 있어요. 이전 요청이 먼저 접수되면 그 결과를 보여드려요.
          </StatusMessage>}
          {actions.canCheck && (
            <>
              <StatusMessage kind={view.phase === "CONFLICT" || registration.delayed ? "warning" : "loading"}>{
                view.phase === "PENDING" ? registration.delayed ? "경매 생성이 지연되고 있어요." : "상품을 접수했어요. 경매 생성 대기 중입니다."
                  : view.phase === "CONFLICT" ? "이 등록 키와 이전 요청 내용이 달라요." : "등록 결과를 아직 확인하지 못했어요."
              }</StatusMessage>
              {view.notice === "NOT_FOUND" && <p>아직 조회되지 않아요. 같은 등록의 상태를 다시 확인하세요.</p>}
              <Button variant="secondary" onClick={registration.check} disabled={registration.checking}>상태 다시 확인</Button>
              {actions.canRetry && <Button variant="secondary" onClick={registration.retry} disabled={registration.checking}>같은 요청 다시 보내기</Button>}
              {actions.canResume && <Button variant="secondary" onClick={registration.resume} disabled={registration.checking}>같은 등록 이어서 입력</Button>}
            </>
          )}
          {view.phase === "REJECTED" && (
            <>
              <StatusMessage kind="error">{view.reason === "START_TIME_PASSED"
                ? "경매를 생성하지 못했어요. 시작 시각이 지났습니다."
                : "경매를 생성하지 못했어요. 경매 일정을 확인하세요."}</StatusMessage>
              {actions.canReset && <Button variant="secondary" onClick={registration.reset}>일정 수정 후 새로 등록</Button>}
            </>
          )}
          {view.auctionId && (
            <>
              <StatusMessage kind="success">경매가 생성됐어요.</StatusMessage>
              <Link className="ui-button ui-button--primary ui-button--md" to={`/auctions/${encodeURIComponent(view.auctionId)}`}>경매 상세 보기</Link>
              {actions.canReset && (relist
                ? <Link className="ui-button ui-button--secondary" to="/listings/new" replace onClick={event => {
                  if (!registration.reset()) event.preventDefault();
                }}>새 상품 등록</Link>
                : <Button variant="secondary" onClick={() => {
                  if (registration.reset()) {
                    files.current.clear();
                    setSelectionError(undefined);
                    dispatch({ type: "RESET_DRAFT" });
                  }
                }}>새 상품 등록</Button>)}
            </>
          )}
          {actions.showSubmit && (
            <Button type="submit" disabled={!actions.canSubmit}
              pendingLabel={actions.submitting ? "등록 중…" : undefined}>상품 등록</Button>
          )}
        </div>
      </form>
    </PageLayout>
  );
}

function PhotoPreview({ file }: Readonly<{ file?: File }>) {
  const [url, setUrl] = useState<string>();
  useEffect(() => {
    if (!file || !URL.createObjectURL) return;
    const previewUrl = URL.createObjectURL(file);
    setUrl(previewUrl);
    return () => URL.revokeObjectURL(previewUrl);
  }, [file]);
  return file && url ? <img src={url} alt={`${file.name} 미리보기`} /> : null;
}
