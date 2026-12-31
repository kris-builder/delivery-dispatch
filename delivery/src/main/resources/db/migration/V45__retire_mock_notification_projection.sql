-- Stop the previous application before upgrading. First atomically detach its
-- mock-only writer's table, keeping all rows, columns, keys and foreign keys.
SET @v45_mock_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.tables
            WHERE table_schema = DATABASE() AND table_name = 'notify_record'),
    'RENAME TABLE notify_record TO archive_v45_mock_notifications',
    'SELECT 1'
);
PREPARE v45_mock_stmt FROM @v45_mock_sql;
EXECUTE v45_mock_stmt;
DEALLOCATE PREPARE v45_mock_stmt;

-- Do not inspect any historical row values. This guard also makes retries safe
-- if the rename or empty DROP committed before Flyway wrote its success marker.
SET @v45_mock_has_rows = 1;
SET @v45_mock_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.tables
            WHERE table_schema = DATABASE() AND table_name = 'archive_v45_mock_notifications'),
    'SELECT EXISTS (SELECT 1 FROM archive_v45_mock_notifications LIMIT 1) INTO @v45_mock_has_rows',
    'SELECT 1'
);
PREPARE v45_mock_stmt FROM @v45_mock_sql;
EXECUTE v45_mock_stmt;
DEALLOCATE PREPARE v45_mock_stmt;

-- Fresh installs do not need an empty archive. Never drop a populated archive.
SET @v45_mock_sql = IF(
    @v45_mock_has_rows = 0,
    'DROP TABLE archive_v45_mock_notifications',
    'SELECT 1'
);
PREPARE v45_mock_stmt FROM @v45_mock_sql;
EXECUTE v45_mock_stmt;
DEALLOCATE PREPARE v45_mock_stmt;
SET @v45_mock_sql = NULL, @v45_mock_has_rows = NULL;
