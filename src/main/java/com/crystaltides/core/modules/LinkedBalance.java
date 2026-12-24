package com.crystaltides.core.modules;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Moves the KilluCoins of linked_accounts.gacha_balance with their web user when a link changes.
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
            "SELECT minecraft_uuid, web_user_id, discord_id, discord_tag, "
                    + "COALESCE(gacha_balance, 0) AS balance, unlocked_tiers FROM linked_accounts ";

    @FunctionalInterface
    interface ConnectionSource {
        Connection get() throws SQLException;
    }

    @FunctionalInterface
    interface Transaction<T> {
        T run(Connection conn) throws SQLException;
    }

    private record Account(String minecraftUuid, String webUserId, String discordId, String discordTag, long balance,
            String unlockedTiers) {}

    private static final int DUPLICATE_KEY = 1062;
    private static final int DEADLOCK = 1213;
    private static final int ATTEMPTS = 3;

    private final ConnectionSource connections;

    LinkedBalance(ConnectionSource connections) {
        this.connections = connections;
    }

    /**
     * Links the Minecraft account to the web user inside the caller's transaction. The web user's coins,
     * tiers and Discord follow them, as on the website, and the coins of a previous owner of the account
     * stay with that owner.
     */
    static void linkWeb(Connection conn, String webUserId, String minecraftUuid, String playerName)
            throws SQLException {
        // Same lock order as the website: the web user's row first, then the Minecraft account.
        Account current = lock(conn, "WHERE web_user_id = ? FOR UPDATE", webUserId);
        Account target = lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid);
        // Already theirs, maybe since another link finished while this one waited for the account.
        if (target != null && webUserId.equalsIgnoreCase(target.webUserId())) {
            update(conn, "UPDATE linked_accounts SET minecraft_name = ? WHERE minecraft_uuid = ?",
                    playerName, minecraftUuid);
            return;
        }

        // What is on an account without a web user belongs to the Minecraft account being linked.
        Account own = target != null && target.webUserId() == null ? target : null;
        if (target != null && own == null) handOff(conn, target.webUserId(), target.balance());
        if (current != null) {
            update(conn, "UPDATE linked_accounts SET web_user_id = NULL, discord_id = NULL, discord_tag = NULL, "
                    + "gacha_balance = 0, unlocked_tiers = NULL WHERE web_user_id = ?", webUserId);
        }

        long balance = Math.addExact(own == null ? 0 : own.balance(), current == null ? 0 : current.balance());
        String tiers = mergeTiers(own == null ? null : own.unlockedTiers(),
                current == null ? null : current.unlockedTiers());
        Account discord = current != null && current.discordId() != null ? current : own;
        // Not an upsert: a duplicate web user means another link won, and it must not touch that row.
        update(conn, target == null
                ? "INSERT INTO linked_accounts (minecraft_name, web_user_id, discord_id, discord_tag, gacha_balance, "
                        + "unlocked_tiers, minecraft_uuid) VALUES (?, ?, ?, ?, ?, ?, ?)"
                : "UPDATE linked_accounts SET minecraft_name = ?, web_user_id = ?, discord_id = ?, discord_tag = ?, "
                        + "gacha_balance = ?, unlocked_tiers = ? WHERE minecraft_uuid = ?",
                playerName, webUserId, discord == null ? null : discord.discordId(),
                discord == null ? null : discord.discordTag(), balance, tiers, minecraftUuid);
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

    /**
     * Pays coins to whoever had the Minecraft account when they were earned, inside the caller's transaction.
     * The account may have another owner by now.
     */
    static void credit(Connection conn, String webUserId, String discordId, String minecraftUuid, long coins)
            throws SQLException {
        if (webUserId != null) {
            if (creditRow(conn, "web_user_id", webUserId, coins)) return;
            // Without a previous handoff all their other coins are in the website profile.
            update(conn, "INSERT INTO web_balance_handoffs (web_user_id, balance, include_profile) VALUES (?, ?, TRUE) "
                    + "ON DUPLICATE KEY UPDATE balance = balance + VALUES(balance)", webUserId, coins);
            return;
        }
        if (creditRow(conn, "discord_id", discordId, coins)) return;
        // Coins without a web user belong to the Minecraft account.
        update(conn, "INSERT INTO linked_accounts (minecraft_uuid, gacha_balance) VALUES (?, ?) "
                + "ON DUPLICATE KEY UPDATE gacha_balance = COALESCE(gacha_balance, 0) + VALUES(gacha_balance)",
                minecraftUuid, coins);
    }

    private static boolean creditRow(Connection conn, String column, String owner, long coins) throws SQLException {
        String sql = "UPDATE linked_accounts SET gacha_balance = COALESCE(gacha_balance, 0) + ? WHERE " + column + " = ?";
        // A search that waits for a change of link can miss the owner, who is on another row when it ends.
        // The second one has nothing to wait for.
        return update(conn, sql, coins, owner) > 0 || update(conn, sql, coins, owner) > 0;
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

    /**
     * Merges newly discovered unlocked tiers into {@code linked_accounts.unlocked_tiers} inside a
     * row-locking transaction so concurrent {@link #linkWeb} transfers cannot be overwritten.
     *
     * @return the updated JSON tier list, or {@code null} when nothing changed or no row exists.
     */
    String addUnlockedTiers(UUID minecraftUuid, Set<String> discoveredTiers) throws SQLException {
        if (discoveredTiers == null || discoveredTiers.isEmpty()) return null;
        String incoming = mergeTiers(null, String.join(",", discoveredTiers));
        if (incoming == null) return null;
        return transaction(conn -> {
            Account account = lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid.toString());
            if (account == null) return null;
            String merged = mergeTiers(account.unlockedTiers(), incoming);
            if (merged == null || merged.equals(account.unlockedTiers())) return null;
            update(conn, "UPDATE linked_accounts SET unlocked_tiers = ? WHERE minecraft_uuid = ?",
                    merged, minecraftUuid.toString());
            return merged;
        });
    }

    static String mergeTiers(String first, String second) {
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
                        row.getString("discord_id"), row.getString("discord_tag"), row.getLong("balance"), row.getString("unlocked_tiers")) : null;
            }
        }
    }

    static int update(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            return statement.executeUpdate();
        }
    }

    /** Runs the whole operation again if a concurrent one won, so it must not have effects outside the database. */
    <T> T transaction(Transaction<T> operation) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return attempt(operation);
            } catch (SQLException error) {
                boolean lostRace = error.getErrorCode() == DEADLOCK || error.getErrorCode() == DUPLICATE_KEY;
                if (!lostRace || attempt == ATTEMPTS) throw error;
            }
        }
    }

    private <T> T attempt(Transaction<T> operation) throws SQLException {
        try (Connection conn = connections.get()) {
            // The locks on rows that do not exist yet need this level, whatever the server default is.
            conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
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
