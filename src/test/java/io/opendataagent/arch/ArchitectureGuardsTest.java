package io.opendataagent.arch;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.opendataagent.agent.PendingSqlConfirm;
import io.opendataagent.config.BusinessDataSourceRouter;
import io.opendataagent.model.dto.dsl.EnrichedQueryDSL;
import io.opendataagent.semantic.pipeline.CompiledQueryPlan;
import io.opendataagent.semantic.security.SqlSafetyValidator;
import io.opendataagent.tools.SqlExecuteTool;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic architecture &amp; static guardrails enforced automatically during {@code mvn test} and CI.
 * <p>
 * Every violation message explicitly reports:
 * <ol>
 *   <li>the violating file/class/symbol,</li>
 *   <li>the architectural invariant being protected, and</li>
 *   <li>the recommended fix for both humans and coding agents.</li>
 * </ol>
 */
class ArchitectureGuardsTest {

    private static final Path PROJECT_ROOT = Path.of("").toAbsolutePath();
    private static final Path CLASSES_DIR = PROJECT_ROOT.resolve("target/classes");
    private static final Path MAPPER_DIR = PROJECT_ROOT.resolve("src/main/resources/mapper");
    private static final Path MIGRATIONS_DIR = PROJECT_ROOT.resolve("docker/migrations");
    private static final Path RESOURCES_DIR = PROJECT_ROOT.resolve("src/main/resources");
    private static final Path STATIC_DIR = PROJECT_ROOT.resolve("src/main/resources/static");

    private static final Pattern FORBIDDEN_TOOL_PARAM_NAME = Pattern.compile(
            "(?i)^(raw_?sql|sql|sql_?query|sql_?text|sql_?params|jdbc_?params|enriched_?dsl|compiled_?plan)$");

    private static final Pattern SELECT_STAR = Pattern.compile("(?i)\\bSELECT\\s+(?:DISTINCT\\s+)?\\*");
    private static final Pattern MYSQL_OR_ORACLE_SYNTAX = Pattern.compile("(?i)\\b(IFNULL|NVL)\\s*\\(|\\bROWNUM\\b|`");

    private static final Pattern UNPROTECTED_DROP_TABLE = Pattern.compile(
            "(?i)\\bDROP\\s+TABLE\\b(?!\\s+IF\\s+EXISTS\\b)");
    private static final Pattern DESTRUCTIVE_TRUNCATE_OR_DELETE = Pattern.compile(
            "(?i)\\b(TRUNCATE\\s+TABLE|TRUNCATE\\s+\\w+|DELETE\\s+FROM)\\b");
    private static final Pattern NON_IDEMPOTENT_CREATE_TABLE = Pattern.compile(
            "(?i)\\bCREATE\\s+TABLE\\b(?!\\s+IF\\s+NOT\\s+EXISTS\\b)");
    private static final Pattern NON_IDEMPOTENT_ADD_COLUMN = Pattern.compile(
            "(?i)\\bADD\\s+COLUMN\\b(?!\\s+IF\\s+NOT\\s+EXISTS\\b)");

    private static final Pattern LOCAL_SECRET_FILE = Pattern.compile("(?i)^(application-local\\..*|\\.env.*)$");
    private static final Pattern LITERAL_API_KEY = Pattern.compile("sk-[A-Za-z0-9_-]{20,}");
    private static final Pattern EXTERNAL_CDN_TAG = Pattern.compile(
            "(?i)<(?:script|link)\\b[^>]*(?:src|href)\\s*=\\s*[\"']https?://");
    private static final String FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE = "io.agentscope.core.a2a.agent.";
    private static final Pattern FORBIDDEN_EXTERNAL_AGENT_TOOL = Pattern.compile(
            "(?i)^(call_external_agent|call_remote_agent)$");
    private static final Pattern FORBIDDEN_LEGACY_A2A_NAME = Pattern.compile("(?i)a2a");

    // -------------------------------------------------------------------------
    // 1. LLM @Tool surface hard boundary
    // -------------------------------------------------------------------------

    @Test
    void llmToolSurfaceMustNeverAcceptRawSqlOrBypassPipeline() throws Exception {
        List<Class<?>> productionClasses = loadProductionClasses("io.opendataagent");
        assertFalse(productionClasses.isEmpty(),
                "No compiled classes found under " + CLASSES_DIR + "; run `mvn test-compile` first.");

        List<String> violations = new ArrayList<>();
        for (Class<?> clazz : productionClasses) {
            violations.addAll(checkLlmToolClass(clazz));
        }
        assertNoViolations("LLM-to-SQL hard boundary (@Tool surface)", violations);
    }

    static List<String> checkLlmToolClass(Class<?> clazz) {
        List<Method> toolMethods = Arrays.stream(clazz.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Tool.class))
                .toList();
        if (toolMethods.isEmpty()) {
            return List.of();
        }

        List<String> violations = new ArrayList<>();
        for (Field field : clazz.getDeclaredFields()) {
            Class<?> type = field.getType();
            if (SqlExecuteTool.class.isAssignableFrom(type)
                    || JdbcTemplate.class.isAssignableFrom(type)
                    || DataSource.class.isAssignableFrom(type)) {
                violations.add(clazz.getName() + "#" + field.getName() + " (" + type.getSimpleName() + "): "
                        + "@Tool-bearing class must not hold SqlExecuteTool/JdbcTemplate/DataSource directly. "
                        + "Fix: delegate data queries through SemanticQueryPipeline or SqlHitlRunner.");
            }
        }

        for (Method method : toolMethods) {
            for (Parameter param : method.getParameters()) {
                Class<?> pType = param.getType();
                if (EnrichedQueryDSL.class.isAssignableFrom(pType)
                        || CompiledQueryPlan.class.isAssignableFrom(pType)
                        || SqlExecuteTool.class.isAssignableFrom(pType)) {
                    violations.add(clazz.getName() + "#" + method.getName() + " param " + pType.getSimpleName() + ": "
                            + "@Tool method must not accept server-internal SQL/execution artifacts from the LLM. "
                            + "Fix: accept only natural-language questions or structured domain parameters and compile on the server via SemanticQueryPipeline.");
                }
                ToolParam toolParam = param.getAnnotation(ToolParam.class);
                String exposedName = toolParam != null && !toolParam.name().isBlank()
                        ? toolParam.name().trim()
                        : param.getName();
                if (FORBIDDEN_TOOL_PARAM_NAME.matcher(exposedName).matches()) {
                    violations.add(clazz.getName() + "#" + method.getName() + " @ToolParam(\"" + exposedName + "\"): "
                            + "@Tool method must not accept raw SQL or JDBC params from the LLM. "
                            + "Fix: remove raw SQL parameters and route the natural-language question through SemanticQueryPipeline.");
                }
            }
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // 2. HITL immutable CompiledQueryPlan & PendingSqlConfirm contract
    // -------------------------------------------------------------------------

    @Test
    void hitlConfirmationMustBindImmutableCompiledQueryPlan() {
        List<String> violations = new ArrayList<>();
        violations.addAll(checkImmutablePlanClass(CompiledQueryPlan.class, true));
        violations.addAll(checkPendingConfirmClass(PendingSqlConfirm.class));

        CompiledQueryPlan sample = new CompiledQueryPlan(
                "s1", "q1", null, null, "{}", null, "default",
                "SELECT 1", new ArrayList<>(List.of("p1")), 1.0, 1L, 1);
        assertThrows(UnsupportedOperationException.class, () -> sample.getParams().add("tampered"),
                "CompiledQueryPlan.getParams() must return an unmodifiable list to guarantee TOCTOU-free HITL execution. "
                        + "Fix: wrap params with Collections.unmodifiableList(new ArrayList<>(params)).");

        assertNoViolations("HITL immutable execution plan contract", violations);
    }

    static List<String> checkImmutablePlanClass(Class<?> planClass, boolean requireFinalClass) {
        List<String> violations = new ArrayList<>();
        if (requireFinalClass && !Modifier.isFinal(planClass.getModifiers())) {
            violations.add(planClass.getName() + ": CompiledQueryPlan must be `final` to prevent mutable subclasses. "
                    + "Fix: declare `public final class " + planClass.getSimpleName() + "`.");
        }
        for (Field field : planClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            if (!Modifier.isFinal(field.getModifiers())) {
                violations.add(planClass.getName() + "#" + field.getName() + ": field must be `final` so approved SQL/params cannot mutate before execution. "
                        + "Fix: make field `private final` and remove any setter.");
            }
        }
        for (Method method : planClass.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers())
                    && method.getName().startsWith("set")
                    && method.getParameterCount() == 1) {
                violations.add(planClass.getName() + "#" + method.getName() + ": public setter breaks HITL plan immutability. "
                        + "Fix: remove the setter and initialize all fields via the constructor.");
            }
        }
        return violations;
    }

    static List<String> checkPendingConfirmClass(Class<?> confirmClass) {
        List<String> violations = new ArrayList<>(checkImmutablePlanClass(confirmClass, false));
        boolean bindsPlan = false;
        for (Field field : confirmClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            if (CompiledQueryPlan.class.isAssignableFrom(field.getType()) && Modifier.isFinal(field.getModifiers())) {
                bindsPlan = true;
            }
            if (field.getType() == String.class && field.getName().toLowerCase().contains("sql")) {
                violations.add(confirmClass.getName() + "#" + field.getName() + ": PendingSqlConfirm must not store a separate SQL string alongside CompiledQueryPlan. "
                        + "Fix: read SQL exclusively from `plan.getSql()` to guarantee '审什么跑什么'.");
            }
        }
        if (!bindsPlan) {
            violations.add(confirmClass.getName() + ": must hold a `private final CompiledQueryPlan` field. "
                    + "Fix: bind PendingSqlConfirm directly to the immutable CompiledQueryPlan produced by SemanticQueryPipeline.");
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // 3. Dual datasource read-only isolation & AST validator binding
    // -------------------------------------------------------------------------

    @Test
    void businessExecutionPathMustEnforceReadOnlyDatasourceAndAstSafety() throws Exception {
        List<String> violations = new ArrayList<>();

        // SqlExecuteTool must always retain SqlSafetyValidator
        boolean hasAstValidator = Arrays.stream(SqlExecuteTool.class.getDeclaredFields())
                .anyMatch(f -> SqlSafetyValidator.class.isAssignableFrom(f.getType()));
        if (!hasAstValidator) {
            violations.add(SqlExecuteTool.class.getName() + ": missing SqlSafetyValidator field. "
                    + "Fix: inject and invoke SqlSafetyValidator before every business SQL execute/EXPLAIN call.");
        }

        // Core business SQL execution beans must explicitly qualify businessJdbcTemplate
        violations.addAll(checkBusinessJdbcQualifier(SqlExecuteTool.class));
        violations.addAll(checkBusinessJdbcQualifier(BusinessDataSourceRouter.class));

        // Nothing in io.opendataagent.tools may inject metaDataSource or unqualified JdbcTemplate
        for (Class<?> toolClass : loadProductionClasses("io.opendataagent.tools")) {
            violations.addAll(checkToolsPackageNoMetaDataSource(toolClass));
        }

        assertNoViolations("Dual datasource isolation & AST safety", violations);
    }

    static List<String> checkBusinessJdbcQualifier(Class<?> clazz) {
        List<String> violations = new ArrayList<>();
        Constructor<?>[] constructors = clazz.getDeclaredConstructors();
        List<Constructor<?>> autowired = Arrays.stream(constructors)
                .filter(c -> c.isAnnotationPresent(Autowired.class))
                .toList();

        List<Constructor<?>> springConstructors = !autowired.isEmpty()
                ? autowired
                : (constructors.length == 1 ? List.of(constructors[0]) : List.of());

        if (springConstructors.isEmpty()) {
            violations.add(clazz.getName() + ": multiple constructors found without @Autowired; Spring bean injection for businessJdbcTemplate is ambiguous. "
                    + "Fix: annotate the Spring constructor with @Autowired and @Qualifier(\"businessJdbcTemplate\").");
            return violations;
        }

        for (Constructor<?> ctor : springConstructors) {
            for (Parameter param : ctor.getParameters()) {
                if (JdbcTemplate.class.isAssignableFrom(param.getType())) {
                    Qualifier qualifier = param.getAnnotation(Qualifier.class);
                    if (qualifier == null || !"businessJdbcTemplate".equals(qualifier.value())) {
                        violations.add(clazz.getName() + " constructor param `" + param.getName() + "` (JdbcTemplate): "
                                + "missing @Qualifier(\"businessJdbcTemplate\"), which risks silently injecting the @Primary read-write metaDataSource jdbcTemplate. "
                                + "Fix: annotate the parameter with @Qualifier(\"businessJdbcTemplate\").");
                    }
                }
                if (DataSource.class.isAssignableFrom(param.getType())) {
                    Qualifier qualifier = param.getAnnotation(Qualifier.class);
                    if (qualifier == null || !"businessDataSource".equals(qualifier.value())) {
                        violations.add(clazz.getName() + " constructor param `" + param.getName() + "` (DataSource): "
                                + "missing @Qualifier(\"businessDataSource\"). "
                                + "Fix: annotate with @Qualifier(\"businessDataSource\") or route via BusinessDataSourceRouter.");
                    }
                }
            }
        }
        return violations;
    }

    static List<String> checkToolsPackageNoMetaDataSource(Class<?> clazz) {
        List<String> violations = new ArrayList<>();
        for (Field field : clazz.getDeclaredFields()) {
            Qualifier q = field.getAnnotation(Qualifier.class);
            if (q != null && ("metaDataSource".equals(q.value()) || "jdbcTemplate".equals(q.value()))) {
                violations.add(clazz.getName() + "#" + field.getName() + ": tools package must never inject @Qualifier(\"" + q.value() + "\"). "
                        + "Fix: use BusinessDataSourceRouter or @Qualifier(\"businessJdbcTemplate\") for business queries, or IDslMetaDataService for metadata.");
            }
        }
        Constructor<?>[] constructors = clazz.getDeclaredConstructors();
        List<Constructor<?>> springCtors = Arrays.stream(constructors)
                .filter(c -> c.isAnnotationPresent(Autowired.class))
                .toList();
        if (springCtors.isEmpty() && constructors.length == 1) {
            springCtors = List.of(constructors[0]);
        }
        for (Constructor<?> ctor : springCtors) {
            for (Parameter param : ctor.getParameters()) {
                Qualifier q = param.getAnnotation(Qualifier.class);
                if (q != null && ("metaDataSource".equals(q.value()) || "jdbcTemplate".equals(q.value()))) {
                    violations.add(clazz.getName() + " constructor param `" + param.getName() + "`: "
                            + "tools package must not inject read-write meta datasource (`" + q.value() + "`). "
                            + "Fix: use @Qualifier(\"businessJdbcTemplate\") or BusinessDataSourceRouter.");
                }
                if (JdbcTemplate.class.isAssignableFrom(param.getType())
                        && (q == null || !"businessJdbcTemplate".equals(q.value()))) {
                    violations.add(clazz.getName() + " constructor param `" + param.getName() + "` (JdbcTemplate): "
                            + "unqualified JdbcTemplate in tools package resolves to @Primary read-write metaDataSource. "
                            + "Fix: add @Qualifier(\"businessJdbcTemplate\") or inject BusinessDataSourceRouter.");
                }
            }
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // 4. Mapper XML PostgreSQL-only & explicit columns guard
    // -------------------------------------------------------------------------

    @Test
    void mapperXmlMustUsePostgresqlSyntaxAndExplicitColumns() throws IOException {
        assertTrue(Files.isDirectory(MAPPER_DIR), "Mapper XML directory not found: " + MAPPER_DIR);
        List<String> violations = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(MAPPER_DIR)) {
            List<Path> xmlFiles = paths
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".xml"))
                    .sorted()
                    .toList();
            assertFalse(xmlFiles.isEmpty(), "Expected Mapper XML files under " + MAPPER_DIR);
            for (Path xml : xmlFiles) {
                String content = Files.readString(xml, StandardCharsets.UTF_8);
                violations.addAll(checkMapperXml(PROJECT_ROOT.relativize(xml).toString(), content));
            }
        }
        assertNoViolations("Mapper XML PostgreSQL hygiene", violations);
    }

    static List<String> checkMapperXml(String fileLabel, String content) {
        String cleaned = stripXmlCommentsPreservingNewlines(content);
        String[] lines = cleaned.split("\\R", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            if (SELECT_STAR.matcher(line).find()) {
                violations.add(fileLabel + ":" + lineNo + " uses `SELECT *`. "
                        + "Fix: list explicit column names matching the entity fields.");
            }
            Matcher dialectMatcher = MYSQL_OR_ORACLE_SYNTAX.matcher(line);
            if (dialectMatcher.find()) {
                violations.add(fileLabel + ":" + lineNo + " uses non-PostgreSQL syntax (`" + dialectMatcher.group().trim() + "`). "
                        + "Fix: use PostgreSQL syntax (`COALESCE(...)`, `LIMIT ... OFFSET ...`, double quotes `\"...\"`).");
            }
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // 5. Migration SQL idempotency & non-destructive guard
    // -------------------------------------------------------------------------

    @Test
    void migrationSqlMustBeIdempotentAndNonDestructive() throws IOException {
        if (!Files.isDirectory(MIGRATIONS_DIR)) {
            return;
        }
        List<String> violations = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(MIGRATIONS_DIR)) {
            List<Path> sqlFiles = paths
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".sql"))
                    .sorted()
                    .toList();
            for (Path sql : sqlFiles) {
                String content = Files.readString(sql, StandardCharsets.UTF_8);
                violations.addAll(checkMigrationSql(PROJECT_ROOT.relativize(sql).toString(), content));
            }
        }
        assertNoViolations("docker/migrations SQL idempotency & safety", violations);
    }

    static List<String> checkMigrationSql(String fileLabel, String content) {
        String cleaned = stripSqlCommentsPreservingNewlines(content);
        String[] lines = cleaned.split("\\R", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNo = i + 1;
            if (UNPROTECTED_DROP_TABLE.matcher(line).find()) {
                violations.add(fileLabel + ":" + lineNo + " contains unprotected `DROP TABLE`. "
                        + "Fix: avoid destructive table drops in docker/migrations/; use additive idempotent DDL.");
            }
            Matcher destructive = DESTRUCTIVE_TRUNCATE_OR_DELETE.matcher(line);
            if (destructive.find()) {
                violations.add(fileLabel + ":" + lineNo + " contains destructive `" + destructive.group().trim() + "`. "
                        + "Fix: never clear or delete production rows inside docker/migrations/ upgrade scripts.");
            }
            if (NON_IDEMPOTENT_CREATE_TABLE.matcher(line).find()) {
                violations.add(fileLabel + ":" + lineNo + " uses non-idempotent `CREATE TABLE`. "
                        + "Fix: rewrite as `CREATE TABLE IF NOT EXISTS ...` so upgrades can be re-run safely.");
            }
            if (NON_IDEMPOTENT_ADD_COLUMN.matcher(line).find()) {
                violations.add(fileLabel + ":" + lineNo + " uses non-idempotent `ADD COLUMN`. "
                        + "Fix: rewrite as `ADD COLUMN IF NOT EXISTS ...` so upgrades can be re-run safely.");
            }
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // 6. Resource secret hygiene & zero-build single-file frontend guard
    // -------------------------------------------------------------------------

    @Test
    void resourcesMustNotContainLocalSecretsAndFrontendMustBeZeroBuild() throws IOException {
        List<String> violations = new ArrayList<>();

        try (Stream<Path> paths = Files.walk(RESOURCES_DIR)) {
            List<Path> files = paths.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                String rel = PROJECT_ROOT.relativize(file).toString();
                if (LOCAL_SECRET_FILE.matcher(fileName).matches()) {
                    violations.add(rel + ": local secret/override file must not live inside src/main/resources/. "
                            + "Fix: move it to repository-root `config/application-local.yaml` (gitignored) or use environment variables.");
                }
                if (fileName.endsWith(".yaml") || fileName.endsWith(".yml") || fileName.endsWith(".properties")) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    violations.addAll(checkConfigForLiteralSecrets(rel, content));
                }
            }
        }

        // Zero-build frontend check: no Node/bundler manifests in root or static/
        for (Path dir : List.of(PROJECT_ROOT, STATIC_DIR)) {
            for (String forbidden : List.of("package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "vite.config.js", "vite.config.ts", "webpack.config.js")) {
                Path candidate = dir.resolve(forbidden);
                if (Files.exists(candidate)) {
                    violations.add(PROJECT_ROOT.relativize(candidate) + ": Node/npm build toolchain manifest is forbidden. "
                            + "Fix: keep src/main/resources/static/index.html as a zero-build standalone HTML/JS file.");
                }
            }
        }

        Path indexHtml = STATIC_DIR.resolve("index.html");
        assertTrue(Files.isRegularFile(indexHtml), "Expected standalone frontend file: " + indexHtml);
        violations.addAll(checkZeroBuildHtml(
                PROJECT_ROOT.relativize(indexHtml).toString(),
                Files.readString(indexHtml, StandardCharsets.UTF_8)));

        assertNoViolations("Resource secret hygiene & zero-build frontend", violations);
    }

    // -------------------------------------------------------------------------
    // 7. No outbound remote agent calls & Open Data Agent naming guard
    // -------------------------------------------------------------------------

    @Test
    void productionCodeMustNotCallOtherAgentsOrUseLegacyA2aNaming() throws Exception {
        List<Class<?>> productionClasses = loadProductionClasses("io.opendataagent");
        assertFalse(productionClasses.isEmpty(),
                "No compiled classes found under " + CLASSES_DIR + "; run `mvn test-compile` first.");

        List<String> violations = new ArrayList<>();
        for (Class<?> clazz : productionClasses) {
            violations.addAll(checkNoOutboundRemoteAgentOrLegacyNaming(clazz));
        }
        Path pomFile = PROJECT_ROOT.resolve("pom.xml");
        if (Files.isRegularFile(pomFile)) {
            String pomContent = Files.readString(pomFile, StandardCharsets.UTF_8);
            if (pomContent.contains("agentscope-a2a-spring-boot-starter")) {
                violations.add("pom.xml: legacy `agentscope-a2a-spring-boot-starter` dependency must not be reintroduced. "
                        + "Fix: expose external agent tools exclusively via REST/SSE and standard MCP (`POST /mcp`).");
            }
        }
        assertNoViolations("No outbound remote agent calls & Open Data Agent naming", violations);
    }

    static List<String> checkNoOutboundRemoteAgentOrLegacyNaming(Class<?> clazz) {
        List<String> violations = new ArrayList<>();
        if (FORBIDDEN_LEGACY_A2A_NAME.matcher(clazz.getSimpleName()).find()) {
            violations.add(clazz.getName() + ": production class name must not contain `A2A`/`A2a`. "
                    + "Fix: rename with Open Data Agent naming (e.g., DataAgent* or Sql*).");
        }
        ConfigurationProperties cfgProps = clazz.getAnnotation(ConfigurationProperties.class);
        if (cfgProps != null) {
            String prefix = !cfgProps.prefix().isBlank() ? cfgProps.prefix() : cfgProps.value();
            if (FORBIDDEN_LEGACY_A2A_NAME.matcher(prefix).find()) {
                violations.add(clazz.getName() + " @ConfigurationProperties(\"" + prefix + "\"): "
                        + "property prefix must not contain `a2a`. "
                        + "Fix: move under `data-agent.*`.");
            }
        }
        for (Field field : clazz.getDeclaredFields()) {
            String typeName = field.getType().getName();
            String genericName = field.getGenericType().getTypeName();
            if (typeName.startsWith(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)
                    || genericName.contains(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)) {
                violations.add(clazz.getName() + "#" + field.getName() + " (" + genericName + "): "
                        + "outbound remote agent client dependency is forbidden; this project focuses solely on local NL2DSL2SQL. "
                        + "Fix: remove remote client beans and invoke local SemanticQueryPipeline / SqlHitlRunner directly.");
            }
        }
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            for (Parameter param : ctor.getParameters()) {
                String genericName = param.getParameterizedType().getTypeName();
                if (param.getType().getName().startsWith(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)
                        || genericName.contains(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)) {
                    violations.add(clazz.getName() + " constructor param `" + param.getName() + "` (" + genericName + "): "
                            + "outbound remote agent client parameter is forbidden. "
                            + "Fix: remove remote client injection and execute queries in-process.");
                }
            }
        }
        for (Method method : clazz.getDeclaredMethods()) {
            String returnType = method.getGenericReturnType().getTypeName();
            if (method.getReturnType().getName().startsWith(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)
                    || returnType.contains(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)) {
                violations.add(clazz.getName() + "#" + method.getName() + " returns " + returnType + ": "
                        + "creating or exposing outbound remote agent client beans is forbidden. "
                        + "Fix: delete the remote client factory method.");
            }
            for (Parameter param : method.getParameters()) {
                String genericName = param.getParameterizedType().getTypeName();
                if (param.getType().getName().startsWith(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)
                        || genericName.contains(FORBIDDEN_REMOTE_AGENT_CLIENT_PACKAGE)) {
                    violations.add(clazz.getName() + "#" + method.getName() + " param `" + param.getName() + "` (" + genericName + "): "
                            + "outbound remote agent client call parameter is forbidden. "
                            + "Fix: remove remote agent dispatch.");
                }
            }
            Tool tool = method.getAnnotation(Tool.class);
            if (tool != null && FORBIDDEN_EXTERNAL_AGENT_TOOL.matcher(tool.name().trim()).matches()) {
                violations.add(clazz.getName() + "#" + method.getName() + " @Tool(\"" + tool.name() + "\"): "
                        + "calling external/remote agents is forbidden in this NL2DSL2SQL project. "
                        + "Fix: remove external agent tools from DataAgentTools.");
            }
        }
        return violations;
    }

    static List<String> checkConfigForLiteralSecrets(String fileLabel, String content) {
        String[] lines = content.split("\\R", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().startsWith("#")) {
                continue;
            }
            if (LITERAL_API_KEY.matcher(line).find()) {
                violations.add(fileLabel + ":" + (i + 1) + " appears to contain a literal API key (`sk-...`). "
                        + "Fix: replace with an environment placeholder `${LLM_API_KEY:}` and place real keys in `./config/application-local.yaml`.");
            }
        }
        return violations;
    }

    static List<String> checkZeroBuildHtml(String fileLabel, String content) {
        String[] lines = content.split("\\R", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (EXTERNAL_CDN_TAG.matcher(lines[i]).find()) {
                violations.add(fileLabel + ":" + (i + 1) + " loads an external HTTP(S) script/stylesheet CDN dependency. "
                        + "Fix: inline vanilla JS/CSS/SVG so index.html remains zero-build and offline-capable.");
            }
        }
        return violations;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static List<Class<?>> loadProductionClasses(String basePackage) throws IOException, ClassNotFoundException {
        Path packageDir = CLASSES_DIR.resolve(basePackage.replace('.', '/'));
        if (!Files.isDirectory(packageDir)) {
            return List.of();
        }
        List<Path> classFiles;
        try (Stream<Path> stream = Files.walk(packageDir)) {
            classFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".class"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        List<Class<?>> result = new ArrayList<>();
        for (Path classFile : classFiles) {
            String rel = CLASSES_DIR.relativize(classFile).toString();
            String className = rel.substring(0, rel.length() - ".class".length())
                    .replace('\\', '.')
                    .replace('/', '.');
            result.add(Class.forName(className, false, cl));
        }
        return result;
    }

    private static String stripXmlCommentsPreservingNewlines(String xml) {
        return replaceMatchesWithNewlinesOnly(Pattern.compile("<!--[\\s\\S]*?-->"), xml);
    }

    private static String stripSqlCommentsPreservingNewlines(String sql) {
        String withoutBlock = replaceMatchesWithNewlinesOnly(Pattern.compile("/\\*[\\s\\S]*?\\*/"), sql);
        return withoutBlock.replaceAll("--[^\\r\\n]*", "");
    }

    private static String replaceMatchesWithNewlinesOnly(Pattern pattern, String input) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String match = m.group();
            StringBuilder newlines = new StringBuilder();
            for (int i = 0; i < match.length(); i++) {
                if (match.charAt(i) == '\n') {
                    newlines.append('\n');
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(newlines.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static void assertNoViolations(String guardName, List<String> violations) {
        if (!violations.isEmpty()) {
            StringBuilder msg = new StringBuilder();
            msg.append("\n[ArchitectureGuard FAILED] ").append(guardName)
                    .append(" (").append(violations.size()).append(" violation(s)):\n");
            for (int i = 0; i < violations.size(); i++) {
                msg.append("  ").append(i + 1).append(". ").append(violations.get(i)).append('\n');
            }
            throw new AssertionError(msg.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Counterexample self-tests: prove every guard rule catches real violations
    // -------------------------------------------------------------------------

    @Nested
    class GuardRuleSelfTests {

        static class BadRawSqlTool {
            private SqlExecuteTool sqlExecuteTool;

            @Tool(name = "run_raw_sql", description = "bad tool")
            public String run(@ToolParam(name = "sql", description = "raw sql") String sql,
                              EnrichedQueryDSL enriched) {
                return "";
            }
        }

        static class BadMutableConfirm {
            private String sql;

            public void setSql(String sql) {
                this.sql = sql;
            }
        }

        static class BadUnqualifiedBusinessExecutor {
            @Autowired
            public BadUnqualifiedBusinessExecutor(JdbcTemplate jdbcTemplate) {
            }
        }

        @ConfigurationProperties(prefix = "a2a.legacy")
        static class BadA2aLegacyTool {
            @Tool(name = "call_external_agent", description = "forbidden remote agent call")
            public String callExternal(String query) {
                return "";
            }
        }

        @Test
        void catchesRawSqlLlmToolViolation() {
            List<String> violations = checkLlmToolClass(BadRawSqlTool.class);
            assertTrue(violations.size() >= 3, "Expected field, param type, and param name violations: " + violations);
            assertTrue(violations.stream().anyMatch(v -> v.contains("SqlExecuteTool")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("EnrichedQueryDSL")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("SemanticQueryPipeline")));
        }

        @Test
        void catchesMutableHitlConfirmViolation() {
            List<String> violations = checkPendingConfirmClass(BadMutableConfirm.class);
            assertTrue(violations.stream().anyMatch(v -> v.contains("must be `final`")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("public setter")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("CompiledQueryPlan")));
        }

        @Test
        void catchesUnqualifiedJdbcTemplateInBusinessExecutor() {
            List<String> violations = checkBusinessJdbcQualifier(BadUnqualifiedBusinessExecutor.class);
            assertFalse(violations.isEmpty());
            assertTrue(violations.get(0).contains("@Qualifier(\"businessJdbcTemplate\")"));
        }

        @Test
        void catchesBadMapperXmlPatterns() {
            String badXml = """
                    <mapper>
                      <!-- SELECT * in comment must be ignored -->
                      <select id="q1">SELECT * FROM `dsl_metric` WHERE IFNULL(a, 0) = 0</select>
                      <select id="q2">SELECT NVL(a, 0) FROM dsl_metric WHERE ROWNUM &lt; 10</select>
                    </mapper>
                    """;
            List<String> violations = checkMapperXml("BadMapper.xml", badXml);
            assertTrue(violations.stream().anyMatch(v -> v.contains("BadMapper.xml:3") && v.contains("SELECT *")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("BadMapper.xml:3") && v.contains("non-PostgreSQL")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("BadMapper.xml:4") && v.contains("NVL")));
        }

        @Test
        void catchesDestructiveOrNonIdempotentMigrationSql() {
            String badSql = """
                    -- DROP TABLE in comment is ignored
                    CREATE TABLE data_agent.foo (id INT);
                    ALTER TABLE data_agent.foo ADD COLUMN bar TEXT;
                    TRUNCATE TABLE data_agent.foo;
                    DELETE FROM data_agent.foo;
                    DROP TABLE data_agent.foo;
                    """;
            List<String> violations = checkMigrationSql("v9.9.9_bad.sql", badSql);
            assertTrue(violations.stream().anyMatch(v -> v.contains("CREATE TABLE IF NOT EXISTS")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("ADD COLUMN IF NOT EXISTS")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("TRUNCATE")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("DELETE FROM")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("DROP TABLE")));
        }

        @Test
        void catchesLiteralSecretsAndExternalFrontendCdn() {
            List<String> secretViolations = checkConfigForLiteralSecrets(
                    "application.yaml", "api-key: sk-1234567890abcdefghijklmnop\n");
            assertFalse(secretViolations.isEmpty());
            assertTrue(secretViolations.get(0).contains("config/application-local.yaml"));

            List<String> htmlViolations = checkZeroBuildHtml(
                    "index.html", "<script src=\"https://cdn.example.com/vue.global.js\"></script>\n");
            assertFalse(htmlViolations.isEmpty());
            assertTrue(htmlViolations.get(0).contains("zero-build"));
        }

        @Test
        void catchesOutboundRemoteClientAndLegacyA2aNamingViolation() {
            List<String> violations = checkNoOutboundRemoteAgentOrLegacyNaming(BadA2aLegacyTool.class);
            assertTrue(violations.size() >= 3, "Expected class name, prefix, and external tool violations: " + violations);
            assertTrue(violations.stream().anyMatch(v -> v.contains("must not contain `A2A`/`A2a`")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("data-agent.*")));
            assertTrue(violations.stream().anyMatch(v -> v.contains("call_external_agent")));
        }
    }
}
