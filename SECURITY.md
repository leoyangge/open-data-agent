# Security Policy

## Supported Versions

| Version | Supported |
|---|---|
| `0.6.x` | Yes |
| `0.5.x` | Security fixes only |
| `< 0.5.0` | No |

## Defense-in-Depth Security Architecture

Open Data Agent is designed for enterprise read-only analytics with multiple independent security layers:

1. **LLM-to-SQL Boundary**: LLMs never generate, edit, or relay executable SQL. Queries are compiled server-side through `SemanticDslValidator -> SemanticDslEnricher -> DslTranslator -> SqlSafetyValidator`.
2. **AST Read-Only SQL Whitelist**: `SqlSafetyValidator` parses every generated PostgreSQL statement with JSqlParser, enforcing single-statement `SELECT` / read-only `WITH` CTEs, strict PostgreSQL function whitelists, and blocking restricted system/metadata schemas (`pg_catalog`, `information_schema`, `data_agent`, `pg_toast`).
3. **Dual-Datasource Isolation**: Business queries run on a dedicated read-only pool (`businessDataSource` / `BusinessDataSourceRouter`) with a least-privilege read-only DB role (`data_agent_reader`), `readOnly=true`, session `statement_timeout`, and `maxRows`.
4. **Fail-Closed Row-Level Security (RLS) & Identity Verification**:
   - `dsl_filter(filter_scope='ROW_PERMISSION')` compiles `:user.<key>` placeholders into JDBC `?` parameters and rejects queries when required user context keys are absent.
   - Set `DATA_AGENT_USER_CONTEXT_MODE=signed` (HMAC-SHA256) or `jwt` (HS256 Bearer) with a strong `DATA_AGENT_USER_CONTEXT_SECRET` in production so clients cannot spoof identity headers.
5. **API Authentication & Minimal Exposure**:
   - Enable `API_KEY_REQUIRED=true` and configure a high-entropy `DATA_AGENT_API_KEY` (compared in constant time via `MessageDigest.isEqual`) protecting `/api/v1/**` and `/mcp/**`.
   - In production gateways, restrict mutating metadata management routes (`POST /api/v1/metadata/**`) to internal modeling operators or CI/CD pipelines, exposing only `/api/v1/chat`, `/api/v1/chat/confirm`, and `/mcp` to end users.
6. **Safe YAML Parsing**: Declarative semantic model imports (`SemanticModelYamlService`) parse YAML strictly with SnakeYAML `SafeConstructor`, preventing arbitrary object instantiation / gadget deserialization.
7. **Secret Hygiene**: Never commit `.env` or `config/application-local.yaml`, and never place secrets under `src/main/resources/`. Use `${ENV_VAR}` placeholders in `dsl_datasource` credentials.

## Reporting a Vulnerability

**Please do not report security vulnerabilities via public GitHub Issues.**

If you discover a security vulnerability (such as SQL injection, AST whitelist bypass, RLS bypass, authentication bypass, YAML deserialization, or XSS):

1. Use **GitHub Security Advisories** ("Report a vulnerability" under the repository's **Security** tab), or contact the maintainers privately through the project's security contact channel.
2. Provide:
   - A clear description of the vulnerability and affected component/version
   - Minimal reproduction steps or proof-of-concept request/DSL/SQL
   - Potential security impact and any suggested remediation
3. We aim to acknowledge reports within **48 hours** and coordinate a patch and disclosure timeline with the reporter.
