import { useEffect, useState } from "react";
import { NavLink, useLocation } from "react-router-dom";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";

export const notificationChanged = "bidflow:notification-changed";
export const notificationEndpoint = "/api/v1/me/notifications";

export function NotificationLink({ apiBaseUrl, access }: Readonly<{ apiBaseUrl: string; access: AccessTokenSource }>) {
  const [unread, setUnread] = useState(false);
  const { pathname } = useLocation();

  useEffect(() => {
    const send = protectApiRequest(apiBaseUrl, fetch, access);
    let active: AbortController | undefined;
    const refresh = async () => {
      active?.abort();
      const request = new AbortController();
      active = request;
      try {
        const response = await send(joinApiUrl(apiBaseUrl, notificationEndpoint + "/unread"), { signal: request.signal });
        if (!response.ok) return;
        const data = await response.json();
        if (!request.signal.aborted) setUnread(data.unread === true);
      } catch { /* The inbox remains available when the indicator fails to load. */ }
    };
    void refresh();
    const interval = window.setInterval(() => {
      if (document.visibilityState === "visible") void refresh();
    }, 30_000);
    window.addEventListener("focus", refresh);
    window.addEventListener(notificationChanged, refresh);
    return () => {
      active?.abort();
      window.clearInterval(interval);
      window.removeEventListener("focus", refresh);
      window.removeEventListener(notificationChanged, refresh);
    };
  }, [access, apiBaseUrl, pathname]);

  return <NavLink to="/me/notifications" className="notification-link">
    알림{unread && <span className="notification-link__dot" role="img" aria-label="읽지 않은 알림 있음" />}
  </NavLink>;
}
