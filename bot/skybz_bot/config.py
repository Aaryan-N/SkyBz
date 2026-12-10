"""Settings from the environment. DISCORD_TOKEN, BOT_OWNER_ID and ADMIN_TOKEN are required; everything else has a
default. Built like Talon's config, but locked to one Discord user (plus an optional allowlist) instead of roles."""

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    discord_token: str
    backend_url: str
    admin_token: str
    data_dir: str
    owner_id: int
    allowed_ids: frozenset
    name: str
    log_level: str

    def allowed(self, user_id: int) -> bool:
        return user_id == self.owner_id or user_id in self.allowed_ids


def _ids(raw: str) -> frozenset:
    return frozenset(int(x) for x in (raw or "").replace(",", " ").split() if x.isdigit())


def load(env=os.environ) -> Settings:
    token = env.get("DISCORD_TOKEN", "").strip()
    if not token:
        # Exit 0 so compose (restart: on-failure) leaves the bot stopped instead of restarting it forever.
        print("SkyBz bot is off: set DISCORD_TOKEN in .env to turn it on", flush=True)
        raise SystemExit(0)
    owner = env.get("BOT_OWNER_ID", "").strip()
    if not owner.isdigit():
        print("SkyBz bot is off: BOT_OWNER_ID must be your Discord user id (the only person who may use it)", flush=True)
        raise SystemExit(0)
    admin = env.get("ADMIN_TOKEN", "").strip()
    if len(admin) < 16:
        print("SkyBz bot is off: ADMIN_TOKEN must be set (16+ characters) so it can use the backend's admin API", flush=True)
        raise SystemExit(0)
    return Settings(
        discord_token=token,
        backend_url=env.get("BOT_BACKEND_URL", "http://127.0.0.1:8090").rstrip("/"),
        admin_token=admin,
        data_dir=env.get("BOT_DATA_DIR", "data/bot"),
        owner_id=int(owner),
        allowed_ids=_ids(env.get("BOT_ALLOWED_USER_IDS", "")),
        name=env.get("BOT_NAME", "SkyBz").strip() or "SkyBz",
        log_level=env.get("BOT_LOG_LEVEL", env.get("LOG_LEVEL", "INFO")).upper(),
    )
