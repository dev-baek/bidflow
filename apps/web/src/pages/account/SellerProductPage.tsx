import { useEffect, useState, type FormEvent } from "react";
import { useNavigate } from "react-router-dom";
import { listingImageAccept, listingImageLimit, validatePhotoSelection } from "../../features/listing-form/listing-form-state";
import { createProtectedApiClient, joinApiUrl, type AccessTokenSource } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";
import { RequestStatus, SellerPanel, useSellerAuctionData } from "./SellerAuctionPage";

type Props = { apiBaseUrl: string; access: AccessTokenSource; auctionId: string };
type Product = { version: number; description: string; imageIds: string[] };
type Photo = { id: string; imageId?: string; file?: File; uploadId?: string };

export function SellerProductPage(props: Props) {
  const query = useSellerAuctionData<Product>(props, "/product");
  return <SellerPanel heading="상품 설명·사진 편집">
    {query.view.status === "ready" ? <ProductForm {...props} product={query.view.data}
      endpoint={query.endpoint + "/product"} send={query.send} reload={query.reload} />
      : <RequestStatus view={query.view} reload={query.reload} />}
  </SellerPanel>;
}

function ProductForm({ apiBaseUrl, access, auctionId, product, endpoint, send, reload }: Props & {
  product: Product; endpoint: string; send: typeof fetch; reload: () => void;
}) {
  const navigate = useNavigate();
  const [description, setDescription] = useState(product.description);
  const [photos, setPhotos] = useState<Photo[]>(() => product.imageIds.map(id => ({ id, imageId: id })));
  const [busy, setBusy] = useState(false);
  const [stale, setStale] = useState(false);
  const [error, setError] = useState<string>();

  function add(files: File[]) {
    const invalid = validatePhotoSelection(files, photos.length);
    setError(invalid);
    if (invalid) return;
    setPhotos(previous => [...previous, ...files.map(file => ({ id: crypto.randomUUID(), file }))]);
  }

  function move(index: number, offset: number) {
    setPhotos(previous => {
      const next = [...previous];
      const [photo] = next.splice(index, 1);
      if (photo) next.splice(index + offset, 0, photo);
      return next;
    });
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || stale) return;
    if (description.trim().length < 10 || !photos.length) {
      setError("상품 설명을 10자 이상 입력하고 사진을 1장 이상 남겨주세요.");
      return;
    }
    setBusy(true);
    setError(undefined);
    try {
      const client = createProtectedApiClient(apiBaseUrl, fetch, access);
      const images = [];
      for (const photo of photos) {
        if (photo.imageId) {
          images.push({ imageId: photo.imageId });
          continue;
        }
        let uploadId = photo.uploadId;
        if (!uploadId && photo.file) {
          const upload = await client.post<{ uploadId: string; uploadUrl: string; requiredHeaders: Record<string, string> }>(
            "/api/v1/uploads/presign", { contentType: photo.file.type, contentLength: photo.file.size });
          if (!access.token()) throw new Error("session ended");
          const headers = new Headers(upload.requiredHeaders);
          headers.delete("Authorization");
          headers.delete("X-Actor-Id");
          const stored = await fetch(upload.uploadUrl, { method: "PUT", headers, body: photo.file, credentials: "omit" });
          if (!stored.ok) throw new Error("upload failed");
          uploadId = upload.uploadId;
          setPhotos(previous => previous.map(item => item.id === photo.id ? { ...item, uploadId } : item));
        }
        images.push({ uploadId });
      }
      const response = await send(endpoint, {
        method: "PATCH", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ version: product.version, description, images }),
      });
      if (response.ok) {
        navigate("/me/sales?state=SCHEDULED");
        return;
      }
      if (response.status === 409) {
        setStale(true);
        setError("경매가 시작되었거나 정보가 변경되었습니다. 최신 정보를 확인해 주세요.");
        return;
      }
      throw new Error("save failed");
    } catch {
      setError("상품 정보를 저장하지 못했습니다. 사진과 설명을 확인한 뒤 다시 시도해 주세요.");
    } finally {
      setBusy(false);
    }
  }

  return <form className="seller-auction__form" onSubmit={save}>
    <Field id="seller-product-description" label="공개 상품 설명">
      {control => <textarea {...control} rows={5} required minLength={10} maxLength={5000}
        disabled={busy || stale} value={description} onChange={event => setDescription(event.target.value)} />}
    </Field>
    <Field id="seller-product-images" label={`상품 사진 (${photos.length}/${listingImageLimit})`}
      description="첫 번째 사진이 대표 사진으로 표시됩니다. JPEG·PNG·WebP, 각 10 MiB 이하">
      {control => <input {...control} type="file" multiple accept={listingImageAccept}
        disabled={busy || stale || photos.length >= listingImageLimit} onChange={event => {
          add(Array.from(event.currentTarget.files ?? []));
          event.currentTarget.value = "";
        }} />}
    </Field>
    <ul className="listing-photo-grid" aria-label="상품 사진 순서">
      {photos.map((photo, index) => <li className="listing-photo" key={photo.id}>
        <div className="listing-photo-media">
          <Preview file={photo.file} url={photo.imageId ? joinApiUrl(apiBaseUrl,
            `/api/v1/auctions/${encodeURIComponent(auctionId)}/images/${encodeURIComponent(photo.imageId)}`) : undefined}
            name={`상품 사진 ${index + 1}`} />
          {index === 0 && <span className="listing-photo-cover">대표 사진</span>}
        </div>
        <div className="seller-product-photo-actions">
          <Button size="sm" variant="ghost" disabled={busy || stale || index === 0} onClick={() => move(index, -1)}
            aria-label={`사진 ${index + 1} 앞으로`}>앞으로</Button>
          <Button size="sm" variant="ghost" disabled={busy || stale || index === photos.length - 1} onClick={() => move(index, 1)}
            aria-label={`사진 ${index + 1} 뒤로`}>뒤로</Button>
          <Button size="sm" variant="ghost" disabled={busy || stale}
            onClick={() => setPhotos(previous => previous.filter(item => item.id !== photo.id))}
            aria-label={`사진 ${index + 1} 삭제`}>삭제</Button>
        </div>
      </li>)}
    </ul>
    {error && <StatusMessage kind="error">{error}</StatusMessage>}
    <div className="seller-auction__actions">
      {stale ? <Button variant="secondary" onClick={reload}>최신 정보 불러오기</Button>
        : <Button type="submit" pendingLabel={busy ? "저장 중…" : undefined}>상품 정보 저장</Button>}
    </div>
  </form>;
}

function Preview({ file, url, name }: Readonly<{ file?: File; url?: string; name: string }>) {
  const [preview, setPreview] = useState<string>();
  useEffect(() => {
    if (!file) return;
    const object = URL.createObjectURL(file);
    setPreview(object);
    return () => URL.revokeObjectURL(object);
  }, [file]);
  return <img src={preview ?? url} alt={name} />;
}
