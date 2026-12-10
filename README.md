# SkyBz

SkyBz is a Hypixel SkyBlock **Bazaar flipper**: it watches the Bazaar, scores spread flips after tax, and runs your buy
orders and sell offers for you, in **paper-trading mode by default**. It is SkyFlip's sibling: same stack, same
conventions, but a completely separate program.

> **Work in progress.** This README grows feature by feature. See [RESEARCH.md](RESEARCH.md) for the design and
> [SOUL.md](SOUL.md) for the conventions SkyBz follows.

## Parts

```
backend-rs/      Rust backend: Bazaar polling, history, scoring, order manager, REST + WebSocket, dashboard
shared/          Java: protocol, models, Bazaar tax maths
mod-core/        Java: the in-game client without Minecraft (state, executor, UI), tested headless
minecraft-mod/   Fabric 26.3 adapter: overlay, Bazaar executor, keys, commands
```

## Development

```bash
docker compose up -d postgres                  # the database (localhost:5433)
cd backend-rs && cargo run                     # the backend (http://127.0.0.1:8090/health); reads ../.env values from the environment
./gradlew -Pskybz.skipMod=true build           # shared + client core with tests (no Minecraft download)
./gradlew build                                # everything, including the mod jar
./gradlew spotlessApply                        # Java formatting
cd backend-rs && cargo fmt && cargo test       # Rust formatting and tests
```

Windows: Rust needs the Visual Studio C++ Build Tools (`winget install Microsoft.VisualStudio.2022.BuildTools`
with the C++ workload).

## Staying safe

Hypixel does not allow macros or automated actions. Automatic order placement is that kind of automation and can get
an account banned or a profile wiped. SkyBz starts in **dry run** (paper trading, no game interaction), and live
trading only happens if you turn it on yourself.

## License

MIT. See [LICENSE](LICENSE).
