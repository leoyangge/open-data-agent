---
name: Bug Report
about: Report a bug or unexpected behavior in Open Data Agent
title: "[Bug]: "
labels: ["bug"]
assignees: []
---

## Describe the Bug
A clear and concise description of what happened and what you expected to happen.

## Environment
- **Open Data Agent version / commit**: (e.g. `v0.5.0`)
- **Java version**: (e.g. Temurin 21)
- **PostgreSQL version**: (e.g. PostgreSQL 16 + pgvector)
- **LLM & Embedding models**: (e.g. DeepSeek / Qwen / bge-m3)
- **Deployment mode**: (e.g. `mvn spring-boot:run` / `docker compose --profile full`)

## Steps to Reproduce
1. Semantic metadata / YAML snippet (anonymized, **never paste real API keys or passwords**)
2. User question or API request (`POST /api/v1/chat`, `/mcp`, etc.)
3. Generated `SemanticQueryDSL` / SQL (if available from Trace or logs)
4. Actual error or unexpected output

## Logs / Stack Trace
```text
Paste relevant sanitized logs here
```

## Additional Context
Add any other context, screenshots, or proposed fixes.
