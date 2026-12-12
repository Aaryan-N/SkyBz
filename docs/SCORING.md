# How SkyBz scores a flip

Code (in SkyCoord): `engines/bazaar/src/score/` (pure functions: no clock, no I/O, unit-tested). Every snapshot (every ~20 s) every
product with both a buy order and a sell offer is scored; `GET /api/v1/flips` lists them best first, and `?all=true`
also shows the ones that failed a gate, with the reasons.

## 1. Prices

The Bazaar API calls buy orders `sell_summary` and sell offers `buy_summary`. SkyBz calls them **bids** (buy orders,
highest first) and **asks** (sell offers, lowest first).

- **Anchor.** Walking down from the top of each side, the anchor is the first level at which the book holds at least
  `anchorDepthHours` (default 0.05 h, i.e. 3 minutes) of that side's flow, and at least one item. Thinner levels above
  it are treated as **bait**: we let them fill first instead of overpaying to beat them.
- **Our buy order:** anchor bid + 0.1. **Our sell offer:** anchor ask − 0.1. Prices are snapped to the 0.1 grid.
- Products where the sell price is not above the buy price are not scored.

## 2. Profit per item

`net = sellAt × (1 − tax) − buyAt`, `margin = net / buyAt`, where the tax rate follows your Bazaar Flipper level
(`BAZAAR_FLIPPER_LEVEL`: 0 → 1.25 %, 1 → 1.125 %, 2 → 1 %). Tax is taken on the sale only, when the coins are
claimed.

## 3. How fast each leg fills

- **Flow.** Our buy order is filled by **instant-sells** (`sellMovingWeek / 168` per hour); our sell offer is filled
  by **instant-buys** (`buyMovingWeek / 168` per hour). The slower of the two bounds the flip. These are 7-day
  averages.
- **Queue ahead.** Items in orders priced at or better than ours (bait levels) fill before ours.
- **Our share of the flow:**
  `share = 1 / (1 + competitionWeight × competitors) × 1 / (1 + churnPerHour × repriceLagHours)`
  - *competitors*: orders within `nearTopPct` (0.5 %) of the best price on that side;
  - *churn*: how many times per hour, over the last hour, someone took the top of that side (best bid went up / best
    ask went down). Each time it happens our order sits behind theirs for about `repriceLagSeconds` (45 s) until we
    reprice.
- **Quantity:** the largest that fits both the per-item budget (`perItemBudget`, 10M) and a full cycle (both legs)
  within `targetCycleHours` (2 h), capped at Hypixel's 71,680 per order.
- `buyHours = (queueAhead + q) / (instaSells × bidShare)`, `sellHours` likewise, `cycleHours = buyHours + sellHours`.

## 4. The numbers you see

| Field | Meaning |
|---|---|
| `profitPerCycle` | `net × quantity` |
| `profitPerHour` | `profitPerCycle / cycleHours`: what one order slot earns per hour on this product |
| `profitPerCoinHour` | `profitPerHour / capital`: return per coin locked up, per hour |
| `confidence` | `(0.3 + 0.7 × min(1, historyHours / 24)) × (1, or 0.7 if either side has under 3 levels)` |
| `risk` | combined manipulation risk, `1 − Π(1 − r)` over the flags below |
| `score` | `profitPerHour × confidence × (1 − risk)`, used for ranking |

## 5. Gates (a product must pass all of them to be eligible)

| Gate | Default |
|---|---|
| margin after tax | ≥ 1 % (`minMargin`) |
| items per hour on the slower side | ≥ 20 (`minItemsPerHour`) |
| coins per hour traded on the slower side | ≥ 500k (`minCoinFlowPerHour`) |
| one item fits the per-item budget | price ≤ `perItemBudget` |
| manipulation risk | ≤ 60 % (`maxRisk`) |

## 6. Manipulation and trap detectors (`score/detect.rs`)

| Flag | When | Risk |
|---|---|---|
| `wideSpread` | the wider of the top-of-book spread and the spread we would trade at is over 30 %; no history needed | 0.1 → 0.8 at 150 % |
| `spreadBlowup` | spread over 3 % and over 2.5× its 24 h median | 0.2 → 1 |
| `priceSpike` / `priceCrash` | mid price more than 15 % from its 24 h or 7 d median | 0.1 → 1 at 50 % |
| `wall` | one or two orders on a top-3 level holding over 24 h of that side's flow | 0.35 |
| `bookGap` | best buy order over 20 % above the next level (bait or flash order) | 0.3 |
| `fakeDemand` | buy orders hold over 7 days of instant-sells | 0.2 |
| `supplyOverhang` | sell offers hold over 7 days of instant-buys | 0.2 |
| `oneWay` | one side's flow is over 8× the other's | 0.2 |

Every flag carries a plain reason, e.g. `spread 12.0% vs 2.0% usual`, `best buy order is 97.4% above the next one`.

## 7. Known limits

- Flow is a 7-day average. A product whose activity changed today is mis-estimated until the average catches up;
  the price-spike and spread detectors are the safety net.
- The API shows only the top 30 levels per side, and nothing about *who* placed an order.
- Order priority (price, then time) is assumed, as the game's presets suggest; paper trading will check it against
  observed fills.
- The model's weights (`competitionWeight`, `repriceLagSeconds`, detector thresholds) are starting points. The
  backtester is the place to tune them.
