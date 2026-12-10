-- SkyBz V2: Bazaar price history. One row per product per minute (short retention) and one per hour (long
-- retention). Times are epoch milliseconds, like everything else in SkyBz.

CREATE TABLE bazaar_minute (
    product_id        VARCHAR(80)       NOT NULL,
    at                BIGINT            NOT NULL,
    bid               DOUBLE PRECISION  NOT NULL,
    ask               DOUBLE PRECISION  NOT NULL,
    insta_sells_week  BIGINT            NOT NULL,
    insta_buys_week   BIGINT            NOT NULL,
    PRIMARY KEY (product_id, at)
);
CREATE INDEX bazaar_minute_at_idx ON bazaar_minute (at);

CREATE TABLE bazaar_hour (
    product_id        VARCHAR(80)       NOT NULL,
    hour              BIGINT            NOT NULL,
    bid_open          DOUBLE PRECISION  NOT NULL,
    bid_close         DOUBLE PRECISION  NOT NULL,
    bid_low           DOUBLE PRECISION  NOT NULL,
    bid_high          DOUBLE PRECISION  NOT NULL,
    ask_open          DOUBLE PRECISION  NOT NULL,
    ask_close         DOUBLE PRECISION  NOT NULL,
    ask_low           DOUBLE PRECISION  NOT NULL,
    ask_high          DOUBLE PRECISION  NOT NULL,
    insta_sells_week  BIGINT            NOT NULL,
    insta_buys_week   BIGINT            NOT NULL,
    closed_at         BIGINT            NOT NULL,
    PRIMARY KEY (product_id, hour)
);
CREATE INDEX bazaar_hour_hour_idx ON bazaar_hour (hour);
