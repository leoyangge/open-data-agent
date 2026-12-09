---
name: Feature Request
about: Suggest a new feature, PostgreSQL analytical pattern, or semantic DSL enhancement
title: "[Feature]: "
labels: ["enhancement"]
assignees: []
---

## Problem Statement
Describe the user workflow or analytical use case that is currently missing or difficult.

## Proposed Solution
Describe the proposed DSL schema, API endpoint, translator behavior, or UI workflow.

## Security & Architecture Considerations
- Does this preserve the LLM-to-SQL hard boundary (LLM produces DSL, server compiles SQL)?
- Does it require new `dsl_*` schema columns or a migration script?
- Does it affect read-only isolation, AST safety, or RLS?

## Alternatives Considered
Describe any workarounds or alternative designs you considered.
