package com.crystaltides.core.modules;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * KilluCoins of linked accounts. The website changes linked_accounts.gacha_balance while the
 * player is online, so every write here is a transaction over the stored value and never a
 * copy of the balance kept in memory.
 *
 * <p>Without a link, a web user's coins live in the website's own database, which the plugin
 * cannot reach. web_balance_handoffs tells the website what is left to move for each web user:
 * their coins are {@code balance}, plus their website profile if {@code include_profile}, and
 * belong in their linked row if they have one or in their profile if they do not.
 */
final class LinkedBalance {

    static final String CREATE_HANDOFFS = """
            CREATE TABLE IF NOT EXISTS web_balance_handoffs (
                web_user_id VARCHAR(100) PRIMARY KEY,
                balance BIGINT NOT NULL,
                include_profile BOOLEAN NOT NULL,
                created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB
            """;

    private static final String SELECT_ACCOUNT =
            "SELECT minecraft_uuid, web_user_id, COALESCE(gacha_balance, 0) AS balance, unlocked_tiers FROM linked_accounts ";

    @FunctionalInterface
    interface ConnectionSource {
        Connection get() throws SQLException;
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T run(Connection conn) throws SQLException;
    }

    private record Account(String minecraftUuid, String webUserId, long balance, String unlockedTiers) {}

    /** Result of {@link #change}: the stored balance and owner, whether or not the coins moved. */
    record Change(boolean applied, long balance, String webUserId) {}

    private static final int DEADLOCK = 1213;
    private static final int ATTEMPTS = 3;

    private final ConnectionSource connections;

    LinkedBalance(ConnectionSource connections) {
        this.connections = connections;
    }

    /**
     * Adds {@code delta} if the account still belongs to {@code webUserId} (null without a web link) and
     * has enough coins. The link can change while a trade waits for its turn.
     */
    Change change(UUID minecraftUuid, String webUserId, long delta) throws SQLException {
        return transaction(conn -> {
            Account account = lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid.toString());
            if (account == null) return new Change(false, 0, null);
            if (!Objects.equals(account.webUserId(), webUserId) || (delta < 0 && account.balance() < -delta)) {
                return new Change(false, account.balance(), account.webUserId());
            }
            long balance = Math.addExact(account.balance(), delta);
            setBalance(conn, account, balance);
            return new Change(true, balance, webUserId);
        });
    }

    /** Returns coins to the web user who paid them, wherever their balance lives now. */
    void refund(UUID minecraftUuid, String webUserId, long amount) throws SQLException {
        transaction(conn -> {
            // Coins paid without a web user belong to the Minecraft account.
            Account account = webUserId == null
                    ? lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid.toString())
                    : lock(conn, "WHERE web_user_id = ? FOR UPDATE", webUserId);
            if (account != null) {
                setBalance(conn, account, Math.addExact(account.balance(), amount));
            } else if (webUserId != null) {
                handOff(conn, webUserId, amount);
            } else {
                throw new SQLException("No account to refund");
            }
            return null;
        });
    }

    private static void setBalance(Connection conn, Account account, long balance) throws SQLException {
        update(conn, "UPDATE linked_accounts SET gacha_balance = ? WHERE minecraft_uuid = ?",
                balance, account.minecraftUuid());
    }

    /**
     * Links the Minecraft account to the web user inside the caller's transaction. The web user's
     * coins and tiers follow them, and those of a previous owner of the account stay with that owner.
     */
    static void linkWeb(Connection conn, String webUserId, String minecraftUuid, String playerName)
            throws SQLException {
        // Same lock order as the website: the web user's row first, then the Minecraft account.
        Account current = lock(conn, "WHERE web_user_id = ? FOR UPDATE", webUserId);
        if (current != null && minecraftUuid.equals(current.minecraftUuid())) {
            update(conn, "UPDATE linked_accounts SET minecraft_name = ? WHERE minecraft_uuid = ?",
                    playerName, minecraftUuid);
            return;
        }
        Account target = lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid);

        long balance = 0;
        String tiers = null;
        if (target != null && target.webUserId() != null) {
            handOff(conn, target.webUserId(), target.balance());
        } else if (target != null) {
            balance = target.balance();
            tiers = target.unlockedTiers();
        }

        if (current != null) {
            balance = Math.addExact(balance, current.balance());
            tiers = mergeTiers(tiers, current.unlockedTiers());
            update(conn, "UPDATE linked_accounts SET web_user_id = NULL, gacha_balance = 0, unlocked_tiers = NULL "
                    + "WHERE web_user_id = ?", webUserId);
        }

        update(conn, "INSERT INTO linked_accounts (minecraft_uuid, minecraft_name, web_user_id, gacha_balance, unlocked_tiers) "
                + "VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE minecraft_name = VALUES(minecraft_name), "
                + "web_user_id = VALUES(web_user_id), gacha_balance = VALUES(gacha_balance), "
                + "unlocked_tiers = VALUES(unlocked_tiers)", minecraftUuid, playerName, webUserId, balance, tiers);
        if (current == null) collect(conn, webUserId, minecraftUuid);
    }

    /** Removes the web and Discord links, keeping the row and its stats. False if there was no link. */
    boolean unlink(UUID minecraftUuid) throws SQLException {
        return transaction(conn -> {
            Account account = lock(conn, "WHERE minecraft_uuid = ? AND (web_user_id IS NOT NULL OR discord_id IS NOT NULL) "
                    + "FOR UPDATE", minecraftUuid.toString());
            if (account == null) return false;
            if (account.webUserId() != null) {
                handOff(conn, account.webUserId(), account.balance());
                update(conn, "UPDATE linked_accounts SET gacha_balance = 0, unlocked_tiers = NULL WHERE minecraft_uuid = ?",
                        minecraftUuid.toString());
            }
            update(conn, "UPDATE linked_accounts SET web_user_id = NULL, discord_id = NULL, discord_tag = NULL "
                    + "WHERE minecraft_uuid = ?", minecraftUuid.toString());
            return true;
        });
    }

    /** Leaves the coins of a web user who loses their link for the website to store in their profile. */
    private static void handOff(Connection conn, String webUserId, long balance) throws SQLException {
        update(conn, "INSERT INTO web_balance_handoffs (web_user_id, balance, include_profile) VALUES (?, ?, FALSE) "
                + "ON DUPLICATE KEY UPDATE balance = balance + VALUES(balance)", webUserId, balance);
    }

    /** First row of a web user: takes the coins still handed off, or asks the website for the profile's. */
    private static void collect(Connection conn, String webUserId, String minecraftUuid) throws SQLException {
        // Without a previous handoff all their coins are in the website profile.
        update(conn, "INSERT INTO web_balance_handoffs (web_user_id, balance, include_profile) VALUES (?, 0, TRUE) "
                + "ON DUPLICATE KEY UPDATE balance = balance", webUserId);
        update(conn, "UPDATE linked_accounts SET gacha_balance = gacha_balance + "
                + "(SELECT balance FROM web_balance_handoffs WHERE web_user_id = ?) WHERE minecraft_uuid = ?",
                webUserId, minecraftUuid);
        update(conn, "UPDATE web_balance_handoffs SET balance = 0 WHERE web_user_id = ?", webUserId);
        update(conn, "DELETE FROM web_balance_handoffs WHERE web_user_id = ? AND NOT include_profile", webUserId);
    }

    private static String mergeTiers(String first, String second) {
        Set<String> tiers = new LinkedHashSet<>();
        for (String raw : new String[] {first, second}) {
            if (raw == null) continue;
            for (String tier : raw.replaceAll("[\\[\\]\"]", "").split(",")) {
                if (!tier.isBlank()) tiers.add('"' + tier.trim() + '"');
            }
        }
        return tiers.isEmpty() ? null : "[" + String.join(",", tiers) + "]";
    }

    private static Account lock(Connection conn, String where, String key) throws SQLException {
        try (PreparedStatement query = conn.prepareStatement(SELECT_ACCOUNT + where)) {
            query.setString(1, key);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? new Account(row.getString("minecraft_uuid"), row.getString("web_user_id"),
                        row.getLong("balance"), row.getString("unlocked_tiers")) : null;
            }
        }
    }

    private static void update(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            statement.executeUpdate();
        }
    }

    private <T> T transaction(Transaction<T> operation) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return attempt(operation);
            } catch (SQLException error) {
                if (error.getErrorCode() != DEADLOCK || attempt == ATTEMPTS) throw error;
            }
        }
    }

    private <T> T attempt(Transaction<T> operation) throws SQLException {
        try (Connection conn = connections.get()) {
            conn.setAutoCommit(false);
            try {
                T result = operation.run(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                conn.rollback();
                throw error;
            }
        }
    }
}
