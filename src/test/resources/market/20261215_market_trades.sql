CREATE TABLE IF NOT EXISTS market_trades (
    trade_id CHAR(36) PRIMARY KEY,
    minecraft_uuid VARCHAR(36) NOT NULL,
    web_user_id VARCHAR(100),
    discord_id VARCHAR(20),
    item_id VARCHAR(16) NOT NULL CHECK (item_id IN ('trigo', 'hierro')),
    side VARCHAR(4) NOT NULL CHECK (side IN ('buy', 'sell')),
    units INT NOT NULL CHECK (units BETWEEN 1 AND 2304),
    kc_delta BIGINT NOT NULL,
    status VARCHAR(10) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'confirmed', 'reversed')),
    created_at DATETIME(6) NOT NULL,
    settled_at DATETIME(6),
    CONSTRAINT market_trades_delta_matches_side CHECK (
        (side = 'buy' AND kc_delta < 0) OR (side = 'sell' AND kc_delta > 0)
    ),
    INDEX market_trades_pending (minecraft_uuid, status),
    INDEX market_trades_report (status, settled_at)
) ENGINE=InnoDB;
