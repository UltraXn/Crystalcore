package com.crystaltides.core.modules;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.OptionalLong;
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

    private static final int DEADLOCK = 1213;
    private static final int ATTEMPTS = 3;

    private final ConnectionSource connections;

    LinkedBalance(ConnectionSource connections) {
        this.connections = connections;
    }

    /**
     * Links the Minecraft account to the web user inside the caller's transaction and returns the
     * balance of the account. The web user's coins, tiers and Discord follow them, as on the website,
     * and the coins of a previous owner of the account stay with that owner.
     */
    static long linkWeb(Connection conn, String webUserId, String minecraftUuid, String playerName)
            throws SQLException {
        // Same lock order as the website: the web user's row first, then the Minecraft account.
        Account current = lock(conn, "WHERE web_user_id = ? FOR UPDATE", webUserId);
        Account target = lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid);
        // The database compares ids ignoring case, so compare the stored ones.
        if (current != null && target != null && target.webUserId() != null
                && target.webUserId().equals(current.webUserId())) {
            update(conn, "UPDATE linked_accounts SET minecraft_name = ? WHERE minecraft_uuid = ?",
                    playerName, minecraftUuid);
            return current.balance();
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
        update(conn, "INSERT INTO linked_accounts (minecraft_uuid, minecraft_name, web_user_id, discord_id, discord_tag, "
                + "gacha_balance, unlocked_tiers) VALUES (?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE "
                + "minecraft_name = VALUES(minecraft_name), web_user_id = VALUES(web_user_id), "
                + "discord_id = VALUES(discord_id), discord_tag = VALUES(discord_tag), "
                + "gacha_balance = VALUES(gacha_balance), unlocked_tiers = VALUES(unlocked_tiers)",
                minecraftUuid, playerName, webUserId, discord == null ? null : discord.discordId(),
                discord == null ? null : discord.discordTag(), balance, tiers);
        if (current == null) collect(conn, webUserId, minecraftUuid);
        return lock(conn, "WHERE minecraft_uuid = ? FOR UPDATE", minecraftUuid).balance();
    }

    /**
     * Removes the web and Discord links, keeping the row and its stats. Returns the coins that stay with
     * the Minecraft account, or empty if there was no link.
     */
    OptionalLong unlink(UUID minecraftUuid) throws SQLException {
        return transaction(conn -> {
            Account account = lock(conn, "WHERE minecraft_uuid = ? AND (web_user_id IS NOT NULL OR discord_id IS NOT NULL) "
                    + "FOR UPDATE", minecraftUuid.toString());
            if (account == null) return OptionalLong.empty();
            if (account.webUserId() != null) {
                handOff(conn, account.webUserId(), account.balance());
                update(conn, "UPDATE linked_accounts SET gacha_balance = 0, unlocked_tiers = NULL WHERE minecraft_uuid = ?",
                        minecraftUuid.toString());
            }
            update(conn, "UPDATE linked_accounts SET web_user_id = NULL, discord_id = NULL, discord_tag = NULL "
                    + "WHERE minecraft_uuid = ?", minecraftUuid.toString());
            return OptionalLong.of(account.webUserId() == null ? account.balance() : 0);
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
                        row.getString("discord_id"), row.getString("discord_tag"), row.getLong("balance"), row.getString("unlocked_tiers")) : null;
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

    /** Runs the whole operation again after a deadlock, so it must not have effects outside the database. */
    <T> T transaction(Transaction<T> operation) throws SQLException {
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
