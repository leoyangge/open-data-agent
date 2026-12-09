## Summary
Briefly explain what this PR changes and why.

Closes #(issue)

## Type of Change
- [ ] Bug fix (non-breaking)
- [ ] New feature (non-breaking)
- [ ] Breaking change (API, DSL schema, or DB migration)
- [ ] Documentation / Benchmark / DevOps

## Checklist
- [ ] Preserves LLM-to-SQL hard boundary (no raw SQL accepted from LLM or `@Tool` params)
- [ ] Business DB queries use `@Qualifier("businessJdbcTemplate")` / `BusinessDataSourceRouter` and pass `SqlSafetyValidator`
- [ ] Any new Mapper XML uses explicit PostgreSQL column lists (no `SELECT *`, no MySQL/Oracle syntax)
- [ ] Any `docker/migrations/*.sql` changes are 100% idempotent and non-destructive
- [ ] No `application-local.*`, `.env*`, or literal secrets placed under `src/main/resources/`
- [ ] `src/main/resources/static/index.html` remains zero-build with no external CDN dependencies
- [ ] Unit / integration tests added or updated

## Verification
Paste the commands executed and their results:
```bash
mvn -B test -Dtest=ArchitectureGuardsTest
mvn -B clean test
```
