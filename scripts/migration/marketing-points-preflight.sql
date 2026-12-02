-- Read-only aggregate preflight for the points-service data migration.
-- Confirm a pre-existing SELECT-only audit account can read luckyhub and
-- information_schema before running this file.
-- Review the table inventory first; stop if any required table is absent.

SELECT UTC_TIMESTAMP(3) AS audit_execution_utc;

SELECT VERSION() AS mysql_server_version;

SELECT expected.table_schema,
       expected.table_name,
       CASE WHEN actual.table_name IS NULL THEN 0 ELSE 1 END AS table_present
FROM (
    SELECT 'luckyhub' AS table_schema, 'points_account' AS table_name
    UNION ALL SELECT 'luckyhub', 'points_ledger'
    UNION ALL SELECT 'luckyhub', 'points_redemption_order'
    UNION ALL SELECT 'luckyhub', 'sys_user'
    UNION ALL SELECT 'luckyhub', 'product'
    UNION ALL SELECT 'luckyhub', 'product_sku'
) expected
LEFT JOIN information_schema.tables actual
    ON actual.table_schema = expected.table_schema
    AND actual.table_name = expected.table_name
ORDER BY expected.table_schema, expected.table_name;

SELECT COUNT(*) AS points_account_total,
       COALESCE(SUM(account_record.balance = 0), 0) AS zero_balance_account_total,
       COALESCE(SUM(account_record.balance > 0), 0) AS positive_balance_account_total,
       COALESCE(SUM(account_record.balance < 0), 0) AS negative_balance_account_total,
       COALESCE(SUM(user_record.id IS NULL), 0) AS account_missing_marketing_user_total,
       (
           SELECT COUNT(*)
           FROM (
               SELECT user_id
               FROM luckyhub.points_account
               GROUP BY user_id
               HAVING COUNT(*) > 1
           ) duplicate_accounts
       ) AS duplicate_account_user_groups
FROM luckyhub.points_account account_record
LEFT JOIN luckyhub.sys_user user_record ON user_record.id = account_record.user_id;

SELECT COUNT(*) AS accounts_without_ledger_total,
       COALESCE(SUM(account_record.balance <> 0), 0) AS nonzero_accounts_without_ledger_total,
       COALESCE(SUM(
           latest_ledger.id IS NOT NULL
           AND account_record.balance <> latest_ledger.balance_after
       ), 0) AS account_latest_ledger_balance_mismatch_total
FROM luckyhub.points_account account_record
LEFT JOIN (
    SELECT ledger_user.user_id, MAX(ledger_user.id) AS latest_ledger_id
    FROM luckyhub.points_ledger ledger_user
    GROUP BY ledger_user.user_id
) latest_per_user ON latest_per_user.user_id = account_record.user_id
LEFT JOIN luckyhub.points_ledger latest_ledger
    ON latest_ledger.id = latest_per_user.latest_ledger_id;

SELECT ledger.business_type,
       ledger.direction,
       COUNT(*) AS ledger_entry_total
FROM luckyhub.points_ledger ledger
GROUP BY ledger.business_type, ledger.direction
ORDER BY ledger.business_type, ledger.direction;

SELECT COUNT(*) AS points_ledger_total,
       COALESCE(SUM(user_record.id IS NULL), 0) AS ledger_missing_marketing_user_total,
       COALESCE(SUM(account_record.user_id IS NULL), 0) AS ledger_missing_account_total,
       COALESCE(SUM(ledger.amount <= 0), 0) AS ledger_nonpositive_amount_total,
       COALESCE(SUM(ledger.balance_after < 0), 0) AS ledger_negative_balance_snapshot_total,
       (
           SELECT COUNT(*)
           FROM (
               SELECT business_type, business_id
               FROM luckyhub.points_ledger
               GROUP BY business_type, business_id
               HAVING COUNT(*) > 1
           ) duplicate_business_keys
       ) AS duplicate_ledger_business_key_groups
FROM luckyhub.points_ledger ledger
LEFT JOIN luckyhub.sys_user user_record ON user_record.id = ledger.user_id
LEFT JOIN luckyhub.points_account account_record ON account_record.user_id = ledger.user_id;

SELECT COUNT(*) AS reversal_entry_total,
       COALESCE(SUM(
           reversal.business_type = 'REVERSAL'
           AND reversal.reversal_of_ledger_id IS NULL
       ), 0) AS reversal_missing_original_total,
       COALESCE(SUM(
           reversal.reversal_of_ledger_id IS NOT NULL
           AND (
               reversal.business_type <> 'REVERSAL'
               OR reversal.direction <> 'CREDIT'
               OR original_ledger.id IS NULL
               OR original_ledger.business_type <> 'REDEMPTION'
               OR original_ledger.direction <> 'DEBIT'
               OR original_ledger.user_id <> reversal.user_id
               OR original_ledger.amount <> reversal.amount
           )
       ), 0) AS reversal_invalid_link_total,
       COALESCE(SUM(
           reversal.business_type = 'REVERSAL'
           AND reversal.reversal_of_ledger_id IS NOT NULL
           AND original_ledger.id IS NULL
       ), 0) AS reversal_orphan_original_total
FROM luckyhub.points_ledger reversal
LEFT JOIN luckyhub.points_ledger original_ledger
    ON original_ledger.id = reversal.reversal_of_ledger_id
WHERE reversal.business_type = 'REVERSAL'
   OR reversal.reversal_of_ledger_id IS NOT NULL;

SELECT COUNT(*) AS points_redemption_order_total,
       COALESCE(SUM(redemption.status = 'PROCESSING'), 0) AS processing_redemption_total,
       COALESCE(SUM(redemption.status = 'COMPLETED'), 0) AS completed_redemption_total,
       COALESCE(SUM(redemption.status = 'REVERSED'), 0) AS reversed_redemption_total,
       COALESCE(SUM(redemption.sku_id IS NULL), 0) AS redemption_orders_missing_sku_total,
       COALESCE(SUM(redemption.product_type <> 'VIRTUAL'), 0) AS legacy_non_virtual_redemption_total,
       COALESCE(SUM(user_record.id IS NULL), 0) AS redemption_missing_marketing_user_total,
       COALESCE(SUM(
           CAST(redemption.unit_points AS DECIMAL(65, 0)) * redemption.quantity
               <> redemption.total_points
       ), 0) AS redemption_price_calculation_mismatch_total,
       COALESCE(SUM(redemption.status = 'REVERSED' AND redemption.reversal_no IS NULL), 0)
           AS reversed_redemption_missing_reversal_key_total
FROM luckyhub.points_redemption_order redemption
LEFT JOIN luckyhub.sys_user user_record ON user_record.id = redemption.user_id;

SELECT redemption.status,
       COUNT(*) AS redemption_status_total
FROM luckyhub.points_redemption_order redemption
GROUP BY redemption.status
ORDER BY redemption.status;

SELECT redemption.product_type,
       COUNT(*) AS redemption_product_type_total
FROM luckyhub.points_redemption_order redemption
GROUP BY redemption.product_type
ORDER BY redemption.product_type;

SELECT COUNT(*) AS redemption_source_reference_total,
       COALESCE(SUM(redemption.sku_id IS NOT NULL AND sku_record.id IS NULL), 0)
           AS redemption_sku_orders_missing_sku_total,
       COALESCE(SUM(
           redemption.sku_id IS NOT NULL
           AND sku_record.id IS NOT NULL
           AND product_record.id IS NULL
       ), 0) AS redemption_sku_orders_missing_product_total
FROM luckyhub.points_redemption_order redemption
LEFT JOIN luckyhub.product_sku sku_record ON sku_record.id = redemption.sku_id
LEFT JOIN luckyhub.product product_record ON product_record.id = sku_record.product_id;

SELECT COUNT(*) AS settled_redemption_total,
       COALESCE(SUM(
           redemption.status IN ('COMPLETED', 'REVERSED')
           AND (
               debit_ledger.id IS NULL
               OR debit_ledger.user_id <> redemption.user_id
               OR debit_ledger.direction <> 'DEBIT'
               OR debit_ledger.amount <> redemption.total_points
           )
       ), 0) AS completed_redemptions_missing_debit_ledger_total,
       COALESCE(SUM(
           redemption.status = 'REVERSED'
           AND (
               reversal_ledger.id IS NULL
               OR debit_ledger.id IS NULL
               OR reversal_ledger.user_id <> redemption.user_id
               OR reversal_ledger.direction <> 'CREDIT'
               OR reversal_ledger.reversal_of_ledger_id <> debit_ledger.id
               OR reversal_ledger.amount <> debit_ledger.amount
           )
       ), 0) AS reversed_redemptions_missing_reversal_ledger_total
FROM luckyhub.points_redemption_order redemption
LEFT JOIN luckyhub.points_ledger debit_ledger
    ON debit_ledger.business_type = 'REDEMPTION'
    AND debit_ledger.business_id = redemption.redemption_no
LEFT JOIN luckyhub.points_ledger reversal_ledger
    ON reversal_ledger.business_type = 'REVERSAL'
    AND reversal_ledger.business_id = redemption.reversal_no;

SELECT COUNT(*) AS redemption_ledger_entry_total,
       COALESCE(SUM(redemption_record.id IS NULL), 0) AS debit_ledger_missing_redemption_total,
       COALESCE(SUM(
           redemption_record.id IS NOT NULL
           AND (
               redemption_record.user_id <> ledger.user_id
               OR redemption_record.total_points <> ledger.amount
           )
       ), 0) AS debit_ledger_redemption_mismatch_total
FROM luckyhub.points_ledger ledger
LEFT JOIN luckyhub.points_redemption_order redemption_record
    ON redemption_record.redemption_no = ledger.business_id
WHERE ledger.business_type = 'REDEMPTION';
