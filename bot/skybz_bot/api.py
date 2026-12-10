"""The SkyBz backend's admin API, as the bot uses it (Talon's `Backend` pattern: one aiohttp session, the admin token
in a header, the operator's name in `X-Operator` for the audit log)."""

import aiohttp


class BackendError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status
        self.message = message


def operator_header(by):
    """Who asked, for the backend's audit log (header values must be ASCII, so anything else is dropped)."""
    if not by:
        return None
    clean = "".join(c for c in by if c.isprintable() and ord(c) < 128)[:60].strip()
    return {"X-Operator": clean} if clean else None


class Backend:
    def __init__(self, base_url: str, admin_token: str):
        self.base = base_url
        self.token = admin_token
        self._session = None

    async def session(self) -> aiohttp.ClientSession:
        if self._session is None or self._session.closed:
            self._session = aiohttp.ClientSession(
                headers={"X-Admin-Token": self.token, "User-Agent": "SkyBz-bot/1.0"},
                timeout=aiohttp.ClientTimeout(total=40, connect=5),
            )
        return self._session

    async def close(self):
        if self._session is not None:
            await self._session.close()

    async def call(self, method: str, path: str, params=None, body=None, timeout=None, by=None):
        s = await self.session()
        kw = {}
        headers = operator_header(by)
        if headers:
            kw["headers"] = headers
        if timeout is not None:
            kw["timeout"] = aiohttp.ClientTimeout(total=timeout, connect=5)
        try:
            async with s.request(method, self.base + path, params=params, json=body, **kw) as r:
                if r.status == 204:
                    return None
                try:
                    data = await r.json(content_type=None)
                except (aiohttp.ContentTypeError, ValueError):
                    data = None
                if r.status >= 400:
                    msg = (data or {}).get("message") if isinstance(data, dict) else None
                    raise BackendError(r.status, msg or f"HTTP {r.status}")
                return data
        except (aiohttp.ClientError, TimeoutError) as e:
            raise BackendError(0, f"backend unreachable ({e.__class__.__name__})") from e

    async def health(self):
        return await self.call("GET", "/health", timeout=8)
