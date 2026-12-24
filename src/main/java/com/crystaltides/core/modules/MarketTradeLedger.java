package com.crystaltides.core.modules;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;

/**
 * The KilluCoins of each market trade, in the market_trades table of the website's migrations.
 *
 * <p>A trade is pending from the moment it is reserved, when a purchase is charged, until it is settled, when
 * a sale is paid or a purchase that was not delivered is refunded. A Minecraft account has one pending trade
 * at most.
 */
final class MarketTradeLedger {

    enum Reservation { ACCEPTED, NOT_LINKED, INSUFFICIENT_FUNDS, BALANCE_LIMIT, PENDING }

    enum Settlement { CONFIRMED, REVERSED }

    /** {@code delta} is what the trade changes the balance by: negative for a purchase. */
    record Trade(UUID id, UUID account, String item, int units, long delta) {}

    /** The website reads balances as JavaScript numbers, which are exact up to here. */
    static final long MAX_BALANCE = 9_007_199_254_740_991L;

    private static final int NO_SUCH_TABLE = 1146;

    private final LinkedBalance balances;

    MarketTradeLedger(LinkedBalance balances) {
        this.balances = balances;
    }

    Reservation reserve(Trade trade) throws SQLException {
        return balances.transaction(conn -> reserve(conn, trade));
    }

    /** The web balance of the account, or 0 if it has none. */
    long balance(UUID account) throws SQLException {
        return balances.transaction(conn -> {
            try (PreparedStatement query = conn.prepareStatement(
                    "SELECT COALESCE(gacha_balance, 0) FROM linked_accounts WHERE minecraft_uuid = ?")) {
                query.setString(1, account.toString());
                try (ResultSet row = query.executeQuery()) {
                    return row.next() ? row.getLong(1) : 0L;
                }
            }
        });
    }

    /** The trade that the account has to settle before the next one, or null. */
    Trade pending(UUID account) throws SQLException {
        return orNull(conn -> findPending(conn, account));
    }

    /**
     * Ends a pending trade. Repeating it changes nothing, so it can follow an unanswered commit. Returns how
     * the trade ended, or null if it was never reserved.
     */
    Settlement settle(Trade trade, Settlement settlement) throws SQLException {
        return orNull(conn -> settle(conn, trade, settlement));
    }

    private static Reservation reserve(Connection conn, Trade trade) throws SQLException {
        String account = trade.account().toString();
        String webUserId;
        String discordId;
        long balance;
        // The lock also keeps two trades of the account from being reserved at once.
        try (PreparedStatement query = conn.prepareStatement("SELECT web_user_id, discord_id, "
                + "COALESCE(gacha_balance, 0) AS balance FROM linked_accounts WHERE minecraft_uuid = ? FOR UPDATE")) {
            query.setString(1, account);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return Reservation.NOT_LINKED;
                webUserId = row.getString("web_user_id");
                discordId = row.getString("discord_id");
                balance = row.getLong("balance");
            }
        }
        if (webUserId == null && discordId == null) return Reservation.NOT_LINKED;
        if (findPending(conn, trade.account()) != null) return Reservation.PENDING;
        boolean purchase = trade.delta() < 0;
        if (purchase && (balance < 0 || trade.delta() == Long.MIN_VALUE || balance < -trade.delta())) {
            return Reservation.INSUFFICIENT_FUNDS;
        }
        if (!purchase && balance > MAX_BALANCE - trade.delta()) return Reservation.BALANCE_LIMIT;
        LinkedBalance.update(conn, "INSERT INTO market_trades (trade_id, minecraft_uuid, web_user_id, discord_id, "
                + "item_id, side, units, kc_delta, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))",
                trade.id().toString(), account, webUserId, discordId, trade.item(), purchase ? "buy" : "sell",
                trade.units(), trade.delta());
        if (purchase) {
            LinkedBalance.update(conn, "UPDATE linked_accounts SET gacha_balance = gacha_balance + ? WHERE minecraft_uuid = ?",
                    trade.delta(), account);
        }
        return Reservation.ACCEPTED;
    }

    private static Settlement settle(Connection conn, Trade trade, Settlement settlement) throws SQLException {
        String webUserId;
        String discordId;
        try (PreparedStatement query = conn.prepareStatement(
                "SELECT web_user_id, discord_id, status FROM market_trades WHERE trade_id = ? FOR UPDATE")) {
            query.setString(1, trade.id().toString());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return null;
                String status = row.getString("status");
                if (!"pending".equals(status)) return Settlement.valueOf(status.toUpperCase(Locale.ROOT));
                webUserId = row.getString("web_user_id");
                discordId = row.getString("discord_id");
            }
        }
        boolean purchase = trade.delta() < 0;
        if (purchase == (settlement == Settlement.REVERSED)) {
            LinkedBalance.credit(conn, webUserId, discordId, trade.account().toString(), Math.abs(trade.delta()));
        }
        LinkedBalance.update(conn, "UPDATE market_trades SET status = ?, settled_at = UTC_TIMESTAMP(6) WHERE trade_id = ?",
                settlement.name().toLowerCase(Locale.ROOT), trade.id().toString());
        return settlement;
    }

    private static Trade findPending(Connection conn, UUID account) throws SQLException {
        try (PreparedStatement query = conn.prepareStatement("SELECT trade_id, item_id, units, kc_delta FROM market_trades "
                + "WHERE minecraft_uuid = ? AND status = 'pending' LIMIT 1")) {
            query.setString(1, account.toString());
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? new Trade(UUID.fromString(row.getString("trade_id")), account,
                        row.getString("item_id"), row.getInt("units"), row.getLong("kc_delta")) : null;
            }
        }
    }

    /** Without the website's migration there are no trades. */
    private <T> T orNull(LinkedBalance.Transaction<T> operation) throws SQLException {
        try {
            return balances.transaction(operation);
        } catch (SQLException error) {
            if (error.getErrorCode() == NO_SUCH_TABLE) return null;
            throw error;
        }
    }
}
