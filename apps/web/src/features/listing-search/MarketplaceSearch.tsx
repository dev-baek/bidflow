import { useRef, useState, type FormEvent } from "react";
import { useNavigate } from "react-router-dom";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { readSearchFilters, searchParamsFrom } from "./search-state";

export function MarketplaceSearch({ placement }: Readonly<{ placement: "home" | "header" }>) {
  const navigate = useNavigate();
  const [keyword, setKeyword] = useState("");
  const [error, setError] = useState<string>();
  const input = useRef<HTMLInputElement>(null);
  const header = placement === "header";

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const result = searchParamsFrom({ ...readSearchFilters(new URLSearchParams()), keyword });
    if (!result.params) {
      setError(result.error);
      input.current?.focus();
      return;
    }
    void navigate(`/listings?${result.params.toString()}`);
  }

  return <form role="search" aria-label={header ? "전체 경매 검색" : "홈 상품 검색"}
    className={header ? "marketplace-entry site-header__search" : "marketplace-entry"} onSubmit={submit}>
    <Field id={`${placement}-listing-keyword`} label={header ? "전체 경매 검색어" : "검색어"} error={error}>
      {control => <input {...control} ref={input} type="search" placeholder="상품명을 입력하세요" value={keyword} onChange={event => {
        setKeyword(event.target.value);
        setError(undefined);
      }} />}
    </Field>
    {header ? <Button type="submit" variant="ghost" className="site-header__search-submit" aria-label="검색">
      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true" focusable="false">
        <circle cx="11" cy="11" r="6" /><path d="m16 16 4 4" />
      </svg>
    </Button> : <Button type="submit">검색</Button>}
  </form>;
}
