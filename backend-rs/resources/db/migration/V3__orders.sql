-- SkyBz V3: the order manager. One row per flip (open or closed; the whole flip is in `data`, the columns are for
-- queries), and periodic equity snapshots for the profit charts. Times are epoch milliseconds.

CREATE TABLE flips (
    id            VARCHAR(60)       PRIMARY KEY,
    product_id    VARCHAR(80)       NOT NULL,
    paper         BOOLEAN           NOT NULL,
    state         VARCHAR(20)       NOT NULL,
    opened_at     BIGINT            NOT NULL,
    updated_at    BIGINT            NOT NULL,
    closed_at     BIGINT,
    close_reason  VARCHAR(60),
    bought_items  BIGINT            NOT NULL,
    bought_coins  DOUBLE PRECISION  NOT NULL,
    sold_items    BIGINT            NOT NULL,
    sold_coins    DOUBLE PRECISION  NOT NULL,
    realized_pnl  DOUBLE PRECISION  NOT NULL,
    data          JSONB             NOT NULL
);
CREATE INDEX flips_open_idx ON flips (opened_at) WHERE closed_at IS NULL;
CREATE INDEX flips_closed_idx ON flips (closed_at) WHERE closed_at IS NOT NULL;

CREATE TABLE equity (
    at         BIGINT            NOT NULL,
    paper      BOOLEAN           NOT NULL,
    purse      DOUBLE PRECISION  NOT NULL,
    locked     DOUBLE PRECISION  NOT NULL,
    inventory  DOUBLE PRECISION  NOT NULL,
    PRIMARY KEY (paper, at)
);
