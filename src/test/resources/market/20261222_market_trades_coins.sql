-- Migration: deposits and withdrawals of physical coins in market_trades
-- Date: 2026-12-22
-- Target DB: MySQL 8.0.19+ or MariaDB 11.4, with the plugin running or not.
-- Requires: 20261215_market_trades.sql
--
-- CrystalCore records them with item_id 'monedas', one unit and the amount in kc_delta: positive for a
-- deposit and negative for a withdrawal. They are not trade: reports must keep asking for 'trigo' and
-- 'hierro', as marketReportService does.
--
-- Existing rows do not change, and older versions of CrystalCore keep working. Applying it again fails in
-- MySQL at the first statement, without changing anything, and changes nothing in MariaDB.

-- MySQL turns the check of the column into one of the table, with the name of the first one without a name.
-- MariaDB skips this comment and replaces the check of the column in the next statement.
/*!80019 ALTER TABLE market_trades DROP CONSTRAINT market_trades_chk_1 */;

ALTER TABLE market_trades
    MODIFY item_id VARCHAR(16) NOT NULL CHECK (item_id IN ('trigo', 'hierro', 'monedas'));
