-- テストデータ投入
--
-- Repository テストの受け入れゲートが読むシード。代表的なだけでなく、ありがちな誤実装を
-- 区別できるように値を選んでいる。
--
--   id | customer | status    | created_at       | 明細合計
--   1  | CUST-001 | CONFIRMED | 2024-06-10 10:00 | 109.97
--   2  | CUST-001 | PENDING   | 2024-06-15 14:30 |  29.97
--   3  | CUST-002 | SHIPPED   | 2024-06-12 09:00 | 104.94
--   4  | CUST-001 | SHIPPED   | 2024-06-01 08:00 | 明細なし
--   5  | CUST-002 | CONFIRMED | 2024-06-11 11:00 | 100.00
--
-- CUST-001 の作成日時降順は 2, 1, 4。id 昇順 (1, 2, 4)・id 降順 (4, 2, 1)・作成日時昇順
-- (4, 1, 2) のどれとも違うので、ORDER BY の取り違えや付け忘れはテストで落ちる。
-- 注文 4 は明細を持たないので、明細を INNER JOIN する実装は注文 4 を返せない。
-- 注文 5 の合計はちょうど 100.00 なので、HighValue(100) の >= と > を区別できる。
-- CONFIRMED は顧客をまたいで 2 件あるので、And の片方の条件だけを見る実装を区別できる。
INSERT INTO orders (customer_id, status, created_at) VALUES
    ('CUST-001', 'CONFIRMED', '2024-06-10 10:00:00'),
    ('CUST-001', 'PENDING',   '2024-06-15 14:30:00'),
    ('CUST-002', 'SHIPPED',   '2024-06-12 09:00:00'),
    ('CUST-001', 'SHIPPED',   '2024-06-01 08:00:00'),
    ('CUST-002', 'CONFIRMED', '2024-06-11 11:00:00');

INSERT INTO order_lines (order_id, product_id, quantity, unit_price) VALUES
    (1, 'PROD-A', 2, 29.99),
    (1, 'PROD-B', 1, 49.99),
    (2, 'PROD-C', 3, 9.99),
    (3, 'PROD-A', 1, 29.99),
    (3, 'PROD-D', 5, 14.99),
    (5, 'PROD-E', 4, 25.00);
