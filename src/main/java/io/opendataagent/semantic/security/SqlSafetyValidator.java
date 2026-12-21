package io.opendataagent.semantic.security;

import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.FromItemVisitorAdapter;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SelectVisitorAdapter;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.select.WithItem;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * AST-based read-only SQL safety validator backed by JSqlParser.
 * <p>
 * Enforces:
 * <ul>
 *   <li>Single-statement SELECT / read-only WITH CTE only (rejects DML/DDL, multi-statement, SELECT INTO, FOR UPDATE/SHARE).</li>
 *   <li>Strict SQL function whitelist (blocks pg_sleep, pg_read_file, set_config, dblink, lo_import, etc., while allowing safe functions like REPLACE).</li>
 *   <li>Blocks table-valued functions in FROM/JOIN and blocks system/metadata schemas (pg_catalog, information_schema, data_agent).</li>
 *   <li>Optional physical table whitelist derived from {@link EnrichedQueryDSL}.</li>
 * </ul>
 */
@Component
public class SqlSafetyValidator {

    private static final Set<String> DEFAULT_ALLOWED_FUNCTIONS = Set.of(
            // Aggregates & PostgreSQL native / statistical aggregates
            "SUM", "COUNT", "AVG", "MIN", "MAX",
            "STRING_AGG", "ARRAY_AGG", "BOOL_AND", "BOOL_OR", "JSON_AGG", "JSONB_AGG",
            "STDDEV", "STDDEV_SAMP", "STDDEV_POP", "VARIANCE", "VAR_SAMP", "VAR_POP",
            "PERCENTILE_CONT", "PERCENTILE_DISC",
            // Window / Analytic
            "LAG", "LEAD", "ROW_NUMBER", "RANK", "DENSE_RANK", "FIRST_VALUE", "LAST_VALUE",
            // Null & Conditional
            "NULLIF", "COALESCE", "GREATEST", "LEAST",
            // Numeric
            "ROUND", "ABS", "CEIL", "CEILING", "FLOOR", "TRUNC", "MOD", "POWER", "SQRT",
            // Date / Time (PostgreSQL)
            "DATE_TRUNC", "DATE_PART", "EXTRACT", "TO_CHAR", "TO_DATE", "AGE", "CURRENT_DATE", "NOW",
            "GENERATE_SERIES",
            // String
            "LOWER", "UPPER", "TRIM", "LTRIM", "RTRIM", "BTRIM", "LENGTH", "CHAR_LENGTH",
            "SUBSTRING", "SUBSTR", "LEFT", "RIGHT", "REPLACE", "CONCAT", "CONCAT_WS", "SPLIT_PART",
            // Type conversion
            "CAST"
    );

    private static final Set<String> ALLOWED_TABLE_FUNCTIONS = Set.of("GENERATE_SERIES");

    private static final Set<String> FORBIDDEN_SCHEMAS = Set.of(
            "pg_catalog", "information_schema", "data_agent", "pg_toast"
    );

    private static final int VERIFIED_CACHE_MAX_SIZE = 256;

    private final Set<String> allowedFunctions;
    private final Map<String, Boolean> verifiedSqlCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > VERIFIED_CACHE_MAX_SIZE;
                }
            });

    public SqlSafetyValidator() {
        this.allowedFunctions = new HashSet<>(DEFAULT_ALLOWED_FUNCTIONS);
    }

    @Value("${dsl.security.extra-allowed-functions:}")
    public void setExtraAllowedFunctions(String extra) {
        if (extra == null || extra.isBlank()) {
            return;
        }
        for (String part : extra.split(",")) {
            String norm = part.trim().toUpperCase(Locale.ROOT);
            if (!norm.isEmpty()) {
                this.allowedFunctions.add(norm);
            }
        }
        verifiedSqlCache.clear();
    }

    /**
     * Validates a read-only SQL query using JSqlParser AST inspection.
     *
     * @param sql SQL string to validate
     * @return trimmed safe SQL
     * @throws IllegalArgumentException if the SQL violates read-only or AST whitelist rules
     */
    public String validate(String sql) {
        return validate(sql, null);
    }

    /**
     * Validates a read-only SQL query and optionally enforces that every referenced physical table
     * belongs to the tables resolved by {@link EnrichedQueryDSL}.
     *
     * @param sql      SQL string to validate
     * @param enriched optional enriched DSL defining the allowed physical tables
     * @return trimmed safe SQL
     * @throws IllegalArgumentException if the SQL violates any safety rule
     */
    public String validate(String sql, EnrichedQueryDSL enriched) {
        String trimmed = sql == null ? "" : sql.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("SQL不能为空");
        }
        if (containsUnquotedSemicolon(trimmed)) {
            throw new IllegalArgumentException("不允许包含分号的多语句SQL");
        }

        Set<String> allowedPhysicalTables = extractAllowedTables(enriched);
        String cacheKey = buildVerifiedCacheKey(trimmed, allowedPhysicalTables);
        if (Boolean.TRUE.equals(verifiedSqlCache.get(cacheKey))) {
            return trimmed;
        }

        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(trimmed);
        } catch (Exception e) {
            throw new IllegalArgumentException("SQL语法校验未通过，无法解析为合法只读查询: " + e.getMessage(), e);
        }

        if (statements == null || statements.getStatements() == null || statements.getStatements().size() != 1) {
            throw new IllegalArgumentException("不允许包含多条SQL语句");
        }

        Statement stmt = statements.getStatements().get(0);
        if (!(stmt instanceof Select select)) {
            throw new IllegalArgumentException("只允许SELECT或只读WITH CTE查询语句");
        }

        SafetyAstWalker walker = new SafetyAstWalker(allowedFunctions, allowedPhysicalTables);
        walker.inspectSelect(select);

        verifiedSqlCache.put(cacheKey, Boolean.TRUE);
        return trimmed;
    }

    private static String buildVerifiedCacheKey(String trimmedSql, Set<String> allowedPhysicalTables) {
        if (allowedPhysicalTables == null || allowedPhysicalTables.isEmpty()) {
            return trimmedSql;
        }
        return trimmedSql + "\0" + String.join(",", new TreeSet<>(allowedPhysicalTables));
    }

    private static Set<String> extractAllowedTables(EnrichedQueryDSL enriched) {
        if (enriched == null) {
            return null;
        }
        Set<String> tables = new HashSet<>();
        collectAllowedTables(tables, enriched);
        return tables.isEmpty() ? null : tables;
    }

    private static void collectAllowedTables(Set<String> tables, EnrichedQueryDSL enriched) {
        if (enriched == null) {
            return;
        }
        addNormalizedTable(tables, enriched.getMainPhysicalTable());
        if (enriched.getJoins() != null) {
            for (EnrichedQueryDSL.EnrichedJoin join : enriched.getJoins()) {
                if (join != null) {
                    addNormalizedTable(tables, join.getPhysicalTable());
                }
            }
        }
        if (enriched.getDrillAcrossBranches() != null) {
            for (EnrichedQueryDSL branch : enriched.getDrillAcrossBranches()) {
                collectAllowedTables(tables, branch);
            }
        }
    }

    private static void addNormalizedTable(Set<String> target, String physicalTable) {
        if (physicalTable == null || physicalTable.isBlank()) {
            return;
        }
        String norm = normalizeIdent(physicalTable);
        target.add(norm);
        int dot = norm.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < norm.length()) {
            target.add(norm.substring(dot + 1));
        }
    }

    private static String normalizeIdent(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\"", "").trim().toLowerCase(Locale.ROOT);
    }

    private static boolean containsUnquotedSemicolon(String sql) {
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'' && !inDoubleQuote) {
                if (inSingleQuote && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i++; // escaped single quote ''
                    continue;
                }
                inSingleQuote = !inSingleQuote;
            } else if (c == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
            } else if (c == ';' && !inSingleQuote && !inDoubleQuote) {
                return true;
            }
        }
        return false;
    }

    private static final class SafetyAstWalker {
        private final Set<String> allowedFunctions;
        private final Set<String> allowedPhysicalTables;
        private final Set<String> cteNames = new HashSet<>();
        private final ExprInspector exprInspector;
        private final FromInspector fromInspector;
        private final SelectInspector selectInspector;

        private SafetyAstWalker(Set<String> allowedFunctions, Set<String> allowedPhysicalTables) {
            this.allowedFunctions = allowedFunctions;
            this.allowedPhysicalTables = allowedPhysicalTables;
            this.selectInspector = new SelectInspector();
            this.fromInspector = new FromInspector();
            this.exprInspector = new ExprInspector();
            this.exprInspector.setSelectVisitor(this.selectInspector);
        }

        void inspectSelect(Select select) {
            if (select == null) {
                return;
            }
            if (select.getForClause() != null) {
                throw new IllegalArgumentException("只读查询不允许使用 FOR UPDATE / FOR SHARE 行锁子句");
            }
            if (select.getWithItemsList() != null) {
                for (WithItem wi : select.getWithItemsList()) {
                    if (wi == null) {
                        continue;
                    }
                    if (wi.getAlias() != null && wi.getAlias().getName() != null) {
                        cteNames.add(normalizeIdent(wi.getAlias().getName()));
                    }
                    if (wi.getSelect() != null) {
                        inspectSelect(wi.getSelect());
                    }
                }
            }
            select.accept(selectInspector);
            inspectOrderBy(select.getOrderByElements());
        }

        private void inspectOrderBy(List<OrderByElement> orderBys) {
            if (orderBys == null) {
                return;
            }
            for (OrderByElement ob : orderBys) {
                if (ob != null && ob.getExpression() != null) {
                    ob.getExpression().accept(exprInspector);
                }
            }
        }

        private void checkFunctionAllowed(String rawName, List<String> multipartName) {
            if (multipartName != null && multipartName.size() > 1) {
                throw new IllegalArgumentException("只读查询不允许调用带 schema 前缀的函数: " + String.join(".", multipartName));
            }
            String name = rawName == null ? "" : rawName.replace("\"", "").trim().toUpperCase(Locale.ROOT);
            if (name.contains(".")) {
                throw new IllegalArgumentException("只读查询不允许调用带 schema 前缀的函数: " + rawName);
            }
            if (!allowedFunctions.contains(name)) {
                throw new IllegalArgumentException("SQL包含未在白名单中的函数: " + name);
            }
        }

        private void checkTableAllowed(Table table) {
            if (table == null) {
                return;
            }
            String schema = normalizeIdent(table.getSchemaName());
            String name = normalizeIdent(table.getName());
            if (!schema.isEmpty() && FORBIDDEN_SCHEMAS.contains(schema)) {
                throw new IllegalArgumentException("禁止访问受限或系统 schema: " + schema + "." + name);
            }
            if (schema.isEmpty() && cteNames.contains(name)) {
                return;
            }
            if (name.startsWith("pg_")) {
                throw new IllegalArgumentException("禁止访问 PostgreSQL 系统表: " + name);
            }
            if (allowedPhysicalTables != null) {
                String full = schema.isEmpty() ? name : schema + "." + name;
                if (!allowedPhysicalTables.contains(full) && !allowedPhysicalTables.contains(name)) {
                    throw new IllegalArgumentException("SQL引用了未授权的物理表: " + full);
                }
            }
        }

        private final class SelectInspector extends SelectVisitorAdapter {
            @Override
            public void visit(PlainSelect plainSelect) {
                if (plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
                    throw new IllegalArgumentException("只读查询不允许使用 SELECT ... INTO 语句");
                }
                if (plainSelect.getIntoTempTable() != null) {
                    throw new IllegalArgumentException("只读查询不允许使用 SELECT ... INTO TEMP 语句");
                }
                if (plainSelect.getForMode() != null || plainSelect.getForUpdateTable() != null
                        || plainSelect.getForClause() != null) {
                    throw new IllegalArgumentException("只读查询不允许使用 FOR UPDATE / FOR SHARE 行锁子句");
                }
                if (plainSelect.getSelectItems() != null) {
                    for (SelectItem<?> item : plainSelect.getSelectItems()) {
                        if (item != null && item.getExpression() != null) {
                            item.getExpression().accept(exprInspector);
                        }
                    }
                }
                if (plainSelect.getFromItem() != null) {
                    plainSelect.getFromItem().accept(fromInspector);
                }
                if (plainSelect.getJoins() != null) {
                    for (Join join : plainSelect.getJoins()) {
                        if (join == null) {
                            continue;
                        }
                        if (join.getFromItem() != null) {
                            join.getFromItem().accept(fromInspector);
                        }
                        Collection<Expression> onExprs = join.getOnExpressions();
                        if (onExprs != null) {
                            for (Expression on : onExprs) {
                                if (on != null) {
                                    on.accept(exprInspector);
                                }
                            }
                        }
                    }
                }
                if (plainSelect.getWhere() != null) {
                    plainSelect.getWhere().accept(exprInspector);
                }
                if (plainSelect.getGroupBy() != null && plainSelect.getGroupBy().getGroupByExpressionList() != null) {
                    for (Object exprObj : plainSelect.getGroupBy().getGroupByExpressionList()) {
                        if (exprObj instanceof Expression expr) {
                            expr.accept(exprInspector);
                        }
                    }
                }
                if (plainSelect.getHaving() != null) {
                    plainSelect.getHaving().accept(exprInspector);
                }
                inspectOrderBy(plainSelect.getOrderByElements());
            }

            @Override
            public void visit(SetOperationList setOpList) {
                if (setOpList.getForClause() != null) {
                    throw new IllegalArgumentException("只读查询不允许使用 FOR UPDATE / FOR SHARE 行锁子句");
                }
                if (setOpList.getSelects() != null) {
                    for (Select sub : setOpList.getSelects()) {
                        inspectSelect(sub);
                    }
                }
                inspectOrderBy(setOpList.getOrderByElements());
            }

            @Override
            public void visit(ParenthesedSelect parenthesedSelect) {
                if (parenthesedSelect.getSelect() != null) {
                    inspectSelect(parenthesedSelect.getSelect());
                }
            }

            @Override
            public void visit(WithItem withItem) {
                if (withItem.getSelect() != null) {
                    inspectSelect(withItem.getSelect());
                }
            }

            @Override
            public void visit(LateralSubSelect lateralSubSelect) {
                if (lateralSubSelect.getSelect() != null) {
                    inspectSelect(lateralSubSelect.getSelect());
                }
            }

            @Override
            public void visit(Values values) {
                if (values.getExpressions() != null) {
                    values.getExpressions().accept(exprInspector);
                }
            }
        }

        private final class FromInspector extends FromItemVisitorAdapter {
            @Override
            public void visit(Table table) {
                checkTableAllowed(table);
            }

            @Override
            public void visit(ParenthesedSelect selectBody) {
                if (selectBody.getSelect() != null) {
                    inspectSelect(selectBody.getSelect());
                }
            }

            @Override
            public void visit(LateralSubSelect lateralSubSelect) {
                if (lateralSubSelect.getSelect() != null) {
                    inspectSelect(lateralSubSelect.getSelect());
                }
            }

            @Override
            public void visit(TableFunction tableFunction) {
                Function fn = tableFunction != null ? tableFunction.getFunction() : null;
                if (fn == null) {
                    throw new IllegalArgumentException("只读查询不允许在 FROM/JOIN 中调用表值函数: " + tableFunction);
                }
                if (fn.getMultipartName() != null && fn.getMultipartName().size() > 1) {
                    throw new IllegalArgumentException("只读查询不允许调用带 schema 前缀的表值函数: " + tableFunction);
                }
                String name = fn.getName() == null ? ""
                        : fn.getName().replace("\"", "").trim().toUpperCase(Locale.ROOT);
                if (name.contains(".") || !ALLOWED_TABLE_FUNCTIONS.contains(name)) {
                    throw new IllegalArgumentException("只读查询不允许在 FROM/JOIN 中调用表值函数: " + tableFunction);
                }
                fn.accept(exprInspector);
            }

            @Override
            public void visit(ParenthesedFromItem parenthesedFromItem) {
                if (parenthesedFromItem.getFromItem() != null) {
                    parenthesedFromItem.getFromItem().accept(this);
                }
                if (parenthesedFromItem.getJoins() != null) {
                    for (Join j : parenthesedFromItem.getJoins()) {
                        if (j != null && j.getFromItem() != null) {
                            j.getFromItem().accept(this);
                        }
                    }
                }
            }
        }

        private final class ExprInspector extends ExpressionVisitorAdapter {
            @Override
            public void visit(Function function) {
                checkFunctionAllowed(function.getName(), function.getMultipartName());
                super.visit(function);
            }

            @Override
            public void visit(AnalyticExpression analytic) {
                checkFunctionAllowed(analytic.getName(), null);
                if (analytic.getExpression() != null) {
                    analytic.getExpression().accept(this);
                }
                if (analytic.getFilterExpression() != null) {
                    analytic.getFilterExpression().accept(this);
                }
                if (analytic.getPartitionExpressionList() != null) {
                    analytic.getPartitionExpressionList().accept(this);
                }
                inspectOrderBy(analytic.getOrderByElements());
                if (analytic.getDefaultValue() != null) {
                    analytic.getDefaultValue().accept(this);
                }
                if (analytic.getOffset() != null) {
                    analytic.getOffset().accept(this);
                }
            }

            @Override
            public void visit(ParenthesedSelect select) {
                if (select.getSelect() != null) {
                    inspectSelect(select.getSelect());
                }
            }

            @Override
            public void visit(Select select) {
                inspectSelect(select);
            }
        }
    }
}
