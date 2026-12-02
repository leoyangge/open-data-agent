-- Open Data Agent: Generic E-Commerce Demo Business Database & Semantic Metadata
CREATE SCHEMA IF NOT EXISTS demo_shop;

-- =====================================================================
-- 1. Demo Business Tables (demo_shop schema)
-- =====================================================================
CREATE TABLE IF NOT EXISTS demo_shop.customers (
    id            BIGSERIAL PRIMARY KEY,
    customer_code VARCHAR(32) NOT NULL UNIQUE,
    customer_name VARCHAR(100) NOT NULL,
    region        VARCHAR(32) NOT NULL,
    tier          VARCHAR(32) NOT NULL,
    registered_at DATE NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_shop.products (
    id           BIGSERIAL PRIMARY KEY,
    sku          VARCHAR(32) NOT NULL UNIQUE,
    product_name VARCHAR(128) NOT NULL,
    category     VARCHAR(64) NOT NULL,
    unit_price   NUMERIC(12, 2) NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_shop.orders (
    id           BIGSERIAL PRIMARY KEY,
    order_no     VARCHAR(32) NOT NULL UNIQUE,
    customer_id  BIGINT NOT NULL REFERENCES demo_shop.customers(id),
    order_date   DATE NOT NULL,
    status       VARCHAR(32) NOT NULL,
    total_amount NUMERIC(12, 2) NOT NULL
);

CREATE TABLE IF NOT EXISTS demo_shop.order_items (
    id          BIGSERIAL PRIMARY KEY,
    order_id    BIGINT NOT NULL REFERENCES demo_shop.orders(id),
    product_id  BIGINT NOT NULL REFERENCES demo_shop.products(id),
    quantity    INT NOT NULL,
    line_amount NUMERIC(12, 2) NOT NULL
);

-- =====================================================================
-- 2. Sample Business Data
-- =====================================================================
INSERT INTO demo_shop.customers (id, customer_code, customer_name, region, tier, registered_at) VALUES
(1, 'C001', 'Alice Chen',   'EAST',  'VIP',     '2025-01-15'),
(2, 'C002', 'Bob Wang',     'NORTH', 'VIP',     '2025-02-10'),
(3, 'C003', 'Carol Lin',    'SOUTH', 'REGULAR', '2025-03-05'),
(4, 'C004', 'David Zhao',   'WEST',  'REGULAR', '2025-04-12'),
(5, 'C005', 'Emma Liu',     'EAST',  'VIP',     '2025-05-20'),
(6, 'C006', 'Frank Sun',    'NORTH', 'NEW',     '2026-01-08'),
(7, 'C007', 'Grace Zhou',   'SOUTH', 'VIP',     '2025-06-18'),
(8, 'C008', 'Henry Wu',     'WEST',  'NEW',     '2026-02-14')
ON CONFLICT (id) DO NOTHING;

INSERT INTO demo_shop.products (id, sku, product_name, category, unit_price) VALUES
(1, 'SKU-101', 'Noise-Canceling Headphones', 'ELECTRONICS', 1299.00),
(2, 'SKU-102', 'Mechanical Keyboard',        'ELECTRONICS',  599.00),
(3, 'SKU-201', 'Merino Wool Jacket',         'APPAREL',      899.00),
(4, 'SKU-202', 'Running Sneakers',           'APPAREL',      649.00),
(5, 'SKU-301', 'Smart Espresso Maker',       'HOME',        2199.00),
(6, 'SKU-302', 'Ergonomic Desk Lamp',        'HOME',         329.00),
(7, 'SKU-401', 'Hydrating Serum 50ml',       'BEAUTY',       420.00),
(8, 'SKU-402', 'Mineral Sunscreen SPF50',    'BEAUTY',       260.00)
ON CONFLICT (id) DO NOTHING;

INSERT INTO demo_shop.orders (id, order_no, customer_id, order_date, status, total_amount) VALUES
(1,  'ORD-20260101', 1, '2026-01-10', 'COMPLETED', 1898.00),
(2,  'ORD-20260102', 2, '2026-01-12', 'COMPLETED', 2199.00),
(3,  'ORD-20260103', 3, '2026-01-15', 'COMPLETED',  899.00),
(4,  'ORD-20260104', 4, '2026-01-18', 'CANCELLED',  649.00),
(5,  'ORD-20260105', 5, '2026-02-02', 'COMPLETED', 2628.00),
(6,  'ORD-20260106', 1, '2026-02-09', 'COMPLETED', 1548.00),
(7,  'ORD-20260107', 6, '2026-02-14', 'COMPLETED',  599.00),
(8,  'ORD-20260108', 7, '2026-02-20', 'COMPLETED', 2459.00),
(9,  'ORD-20260109', 2, '2026-03-03', 'COMPLETED', 1299.00),
(10, 'ORD-20260110', 8, '2026-03-08', 'PENDING',    420.00),
(11, 'ORD-20260111', 5, '2026-03-11', 'COMPLETED', 1948.00),
(12, 'ORD-20260112', 7, '2026-03-15', 'COMPLETED',  978.00)
ON CONFLICT (id) DO NOTHING;

INSERT INTO demo_shop.order_items (id, order_id, product_id, quantity, line_amount) VALUES
(1,  1,  1, 1, 1299.00),
(2,  1,  2, 1,  599.00),
(3,  2,  5, 1, 2199.00),
(4,  3,  3, 1,  899.00),
(5,  4,  4, 1,  649.00),
(6,  5,  5, 1, 2199.00),
(7,  5,  6, 1,  329.00),
(8,  5,  8, 1,  100.00),
(9,  6,  3, 1,  899.00),
(10, 6,  4, 1,  649.00),
(11, 7,  2, 1,  599.00),
(12, 8,  5, 1, 2199.00),
(13, 8,  8, 1,  260.00),
(14, 9,  1, 1, 1299.00),
(15, 10, 7, 1,  420.00),
(16, 11, 1, 1, 1299.00),
(17, 11, 4, 1,  649.00),
(18, 12, 6, 1,  329.00),
(19, 12, 7, 1,  420.00),
(20, 12, 8, 1,  229.00)
ON CONFLICT (id) DO NOTHING;

-- =====================================================================
-- 3. Read-Only Isolation Role for Business DataSource
--    data_agent_reader can ONLY SELECT on demo_shop, NO write/DDL, NO access to data_agent.*
-- =====================================================================
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'data_agent_reader') THEN
        CREATE ROLE data_agent_reader WITH LOGIN PASSWORD 'data_agent_reader';
    END IF;
END
$$;

GRANT USAGE ON SCHEMA demo_shop TO data_agent_reader;
GRANT SELECT ON ALL TABLES IN SCHEMA demo_shop TO data_agent_reader;
ALTER DEFAULT PRIVILEGES IN SCHEMA demo_shop GRANT SELECT ON TABLES TO data_agent_reader;
REVOKE ALL ON SCHEMA data_agent FROM PUBLIC;
REVOKE ALL ON SCHEMA data_agent FROM data_agent_reader;

-- =====================================================================
-- 4. Semantic Layer Metadata (data_agent.dsl_*)
-- =====================================================================
INSERT INTO data_agent.dsl_entity (entity_code, entity_name, entity_type, physical_table, primary_key, description) VALUES
('customer',   'Customer',   'ENTITY', 'customers',   'id', 'Customer master profile including region and membership tier'),
('product',    'Product',    'ENTITY', 'products',    'id', 'Product catalog with SKU, name, category, and unit price'),
('orders',     'Orders',     'ENTITY', 'orders',      'id', 'Sales orders placed by customers with order date, status, and total amount'),
('order_item', 'OrderItem',  'ENTITY', 'order_items', 'id', 'Order line items linking orders and products with quantity and line amount')
ON CONFLICT (entity_code) DO NOTHING;

INSERT INTO data_agent.dsl_attribute (entity_code, attribute_code, attribute_name, physical_column, data_type, attribute_type, is_queryable, is_aggregatable, description) VALUES
('customer',   'customer_code', 'Customer Code',  'customer_code', 'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Unique customer business code'),
('customer',   'customer_name', 'Customer Name',  'customer_name', 'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Customer display name'),
('customer',   'region',        'Region',         'region',        'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Sales region (EAST, NORTH, SOUTH, WEST)'),
('customer',   'customer_tier', 'Customer Tier',  'tier',          'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Customer tier (VIP, REGULAR, NEW)'),
('product',    'sku',           'SKU',            'sku',           'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Product SKU code'),
('product',    'product_name',  'Product Name',   'product_name',  'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Product display name'),
('product',    'category',      'Category',       'category',      'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Product category (ELECTRONICS, APPAREL, HOME, BEAUTY)'),
('product',    'unit_price',    'Unit Price',     'unit_price',    'decimal', 'MEASURE',   TRUE,  TRUE,  'Product unit price'),
('orders',     'order_no',      'Order No',       'order_no',      'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Unique order number'),
('orders',     'order_date',    'Order Date',     'order_date',    'date',    'ATTRIBUTE', TRUE,  FALSE, 'Order placement date'),
('orders',     'order_status',  'Order Status',   'status',        'varchar', 'ATTRIBUTE', TRUE,  FALSE, 'Order status (COMPLETED, PENDING, CANCELLED)'),
('orders',     'total_amount',  'Order Amount',   'total_amount',  'decimal', 'MEASURE',   TRUE,  TRUE,  'Total monetary amount of an order'),
('order_item', 'quantity',      'Item Quantity',  'quantity',      'int',     'MEASURE',   TRUE,  TRUE,  'Units sold in order item'),
('order_item', 'line_amount',   'Line Amount',    'line_amount',   'decimal', 'MEASURE',   TRUE,  TRUE,  'Sales amount for order line item')
ON CONFLICT (entity_code, attribute_code) DO NOTHING;

INSERT INTO data_agent.dsl_relation (relation_code, source_entity, target_entity, relation_type, join_type, join_condition, priority, description) VALUES
('rel_orders_customer',   'orders',     'customer',   'MANY_TO_ONE', 'LEFT JOIN', 'orders.customer_id = customers.id',       10, 'Each order belongs to one customer'),
('rel_order_item_orders', 'order_item', 'orders',     'MANY_TO_ONE', 'LEFT JOIN', 'order_items.order_id = orders.id',        10, 'Each order item belongs to one order'),
('rel_order_item_product','order_item', 'product',    'MANY_TO_ONE', 'LEFT JOIN', 'order_items.product_id = products.id',    10, 'Each order item references one product')
ON CONFLICT (relation_code) DO NOTHING;

INSERT INTO data_agent.dsl_metric (metric_code, metric_name, metric_type, entity_code, aggregation_type, expression, unit, precision_value, result_type, description) VALUES
('total_gmv',       'Total GMV',          'STATISTICS', 'orders',     'SUM',   'SUM(orders.total_amount)',        'CNY',   2, 'NUMBER',  'Total gross merchandise value / total sales revenue across orders'),
('avg_order_value', 'Average Order Value','STATISTICS', 'orders',     'AVG',   'AVG(orders.total_amount)',        'CNY',   2, 'NUMBER',  'Average order value (AOV) across orders'),
('max_order_amount','Max Order Amount',   'STATISTICS', 'orders',     'MAX',   'MAX(orders.total_amount)',        'CNY',   2, 'NUMBER',  'Highest single order amount'),
('order_count',     'Order Count',        'STATISTICS', 'orders',     'COUNT', 'COUNT(orders.id)',                'count', 0, 'INTEGER', 'Total number of orders'),
('customer_count',  'Customer Count',     'STATISTICS', 'customer',   'COUNT', 'COUNT(customers.id)',             'count', 0, 'INTEGER', 'Total number of customers'),
('item_quantity',   'Units Sold',         'STATISTICS', 'order_item', 'SUM',   'SUM(order_items.quantity)',       'units', 0, 'INTEGER', 'Total product units sold'),
('item_sales',      'Item Sales Amount',  'STATISTICS', 'order_item', 'SUM',   'SUM(order_items.line_amount)',    'CNY',   2, 'NUMBER',  'Total sales revenue by line item (supports product category breakdown)')
ON CONFLICT (metric_code) DO NOTHING;

INSERT INTO data_agent.dsl_metric_attribute (metric_code, entity_code, attribute_code, role_type, description) VALUES
('total_gmv',        'orders',     'total_amount', 'MEASURE', 'Order total amount'),
('avg_order_value',  'orders',     'total_amount', 'MEASURE', 'Order total amount'),
('max_order_amount', 'orders',     'total_amount', 'MEASURE', 'Order total amount'),
('item_quantity',    'order_item', 'quantity',     'MEASURE', 'Line item quantity'),
('item_sales',       'order_item', 'line_amount',  'MEASURE', 'Line item sales amount')
ON CONFLICT (metric_code, attribute_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension (dimension_code, dimension_name, entity_code, attribute_code, dimension_type, physical_column, description) VALUES
('region',        'Region',         'customer',   'region',        'ENUM',      'customers.region',      'Customer sales region: EAST, NORTH, SOUTH, WEST'),
('customer_tier', 'Customer Tier',  'customer',   'customer_tier', 'ENUM',      'customers.tier',        'Customer membership tier: VIP, REGULAR, NEW'),
('customer_name', 'Customer Name',  'customer',   'customer_name', 'ATTRIBUTE', 'customers.customer_name','Customer full name'),
('order_status',  'Order Status',   'orders',     'order_status',  'ENUM',      'orders.status',         'Order status: COMPLETED, PENDING, CANCELLED'),
('category',      'Product Category','product',   'category',      'ENUM',      'products.category',     'Product category: ELECTRONICS, APPAREL, HOME, BEAUTY'),
('product_name',  'Product Name',   'product',    'product_name',  'ATTRIBUTE', 'products.product_name', 'Product name')
ON CONFLICT (dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_dimension_value (dimension_code, value_code, value_name, physical_value, description) VALUES
('region',        'EAST',        '华东/East',        'EAST',        'East region'),
('region',        'NORTH',       '华北/North',       'NORTH',       'North region'),
('region',        'SOUTH',       '华南/South',       'SOUTH',       'South region'),
('region',        'WEST',        '西部/West',        'WEST',        'West region'),
('customer_tier', 'VIP',         'VIP客户',          'VIP',         'VIP tier customers'),
('customer_tier', 'REGULAR',     '普通客户',          'REGULAR',     'Regular tier customers'),
('customer_tier', 'NEW',         '新客户',            'NEW',         'New tier customers'),
('order_status',  'COMPLETED',   '已完成',            'COMPLETED',   'Completed orders'),
('order_status',  'PENDING',     '待支付',            'PENDING',     'Pending orders'),
('order_status',  'CANCELLED',   '已取消',            'CANCELLED',   'Cancelled orders'),
('category',      'ELECTRONICS', '数码电子',          'ELECTRONICS', 'Electronics category'),
('category',      'APPAREL',     '服饰鞋包',          'APPAREL',     'Apparel category'),
('category',      'HOME',        '家居生活',          'HOME',        'Home appliances & living'),
('category',      'BEAUTY',      '美妆护肤',          'BEAUTY',      'Beauty & skincare')
ON CONFLICT DO NOTHING;

INSERT INTO data_agent.dsl_metric_dimension (metric_code, dimension_code, relation_type, is_required, description) VALUES
('total_gmv',       'region',        'GROUP', FALSE, 'GMV by customer region'),
('total_gmv',       'customer_tier', 'GROUP', FALSE, 'GMV by customer tier'),
('total_gmv',       'order_status',  'GROUP', FALSE, 'GMV by order status'),
('avg_order_value', 'region',        'GROUP', FALSE, 'AOV by customer region'),
('avg_order_value', 'customer_tier', 'GROUP', FALSE, 'AOV by customer tier'),
('order_count',     'region',        'GROUP', FALSE, 'Order count by customer region'),
('order_count',     'order_status',  'GROUP', FALSE, 'Order count by status'),
('item_quantity',   'category',      'GROUP', FALSE, 'Units sold by product category'),
('item_sales',      'category',      'GROUP', FALSE, 'Item sales by product category'),
('item_sales',      'region',        'GROUP', FALSE, 'Item sales by customer region')
ON CONFLICT (metric_code, dimension_code) DO NOTHING;

INSERT INTO data_agent.dsl_synonym (synonym_text, object_type, object_code, standard_name, description) VALUES
('总销售额', 'METRIC',    'total_gmv',       'Total GMV',       '总成交额/销售额/营收映射 total_gmv'),
('总成交额', 'METRIC',    'total_gmv',       'Total GMV',       'GMV/成交额映射 total_gmv'),
('客单价',   'METRIC',    'avg_order_value', 'Average Order Value', '平均订单金额映射 avg_order_value'),
('平均订单金额','METRIC', 'avg_order_value', 'Average Order Value', '均单金额映射 avg_order_value'),
('订单数',   'METRIC',    'order_count',     'Order Count',     '订单数量/有多少订单映射 order_count'),
('客户数',   'METRIC',    'customer_count',  'Customer Count',  '用户数/客户总数映射 customer_count'),
('销量',     'METRIC',    'item_quantity',   'Units Sold',      '卖出件数/销售数量映射 item_quantity'),
('品类销售额','METRIC',   'item_sales',      'Item Sales Amount','按品类或商品统计销售额映射 item_sales'),
('地区',     'DIMENSION', 'region',          'Region',          '区域/大区映射 region'),
('客户等级', 'DIMENSION', 'customer_tier',   'Customer Tier',   '会员等级/客户分层映射 customer_tier'),
('品类',     'DIMENSION', 'category',        'Product Category','商品分类/类目映射 category'),
('订单状态', 'DIMENSION', 'order_status',    'Order Status',    '状态映射 order_status')
ON CONFLICT DO NOTHING;
