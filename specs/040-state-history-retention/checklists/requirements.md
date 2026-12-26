# Specification Quality Checklist: State History Retention

**Purpose**: Validate specification completeness and quality before proceeding to planning
**Created**: 2026-12-26
**Feature**: [spec.md](../spec.md)

## Content Quality

- [ ] No implementation details: not met as written. The Context section describes the history's key order and its marker, because they decide what the feature can promise (no delete by age; the start is raised before rows go). The requirements name behaviour, not code.
- [x] Focused on user value and business needs (an operator keeps months of state history without a full archive)
- [x] Written for its stakeholders (node operators, maintainers, `vault`, `forge`, `beacon`, `conduit`)
- [x] All mandatory sections completed

## Requirement Completeness

- [x] No [NEEDS CLARIFICATION] markers remain
- [x] Requirements are testable and unambiguous (FR-001 to FR-017 each name a start-up refusal, an answer, an order of writes or a measurement)
- [x] Success criteria are measurable (SC-001 to SC-007); the two margins (FR-014, SC-005) are set by the plan from a measurement
- [x] Success criteria are technology-agnostic (answers, sizes, crash outcomes, one RPC call)
- [x] All acceptance scenarios are defined (User Stories 1 to 4)
- [x] Edge cases are identified
- [x] Scope is clearly bounded (archive nodes only; `since-block` a later slice; no back-fill; no format change)
- [x] Dependencies and assumptions identified (spec 018 §15 and its open live tasks T356, T361)

## Feature Readiness

- [x] All functional requirements have clear acceptance criteria
- [x] User scenarios cover primary flows
- [x] Feature meets measurable outcomes defined in Success Criteria
- [ ] No implementation details leak into specification: see the first item

## Notes

- The two unchecked items are one deliberate deviation, as in specs 018 and 022: a storage spec has to state the layout that bounds it.
- Defaults chosen without asking, each in Assumptions: the window is in blocks; its floor is the reorganisation records (65,536); the default is `all`; a state window longer than the body window is allowed and documented.
- `vault`'s impact analysis (2026-12-26, read-only) came before the spec. Its figures marked as inferred there (the pass's cost per row removed, the ten percent overshoot) are requirements to measure here, not facts.
- `vault` then checked the spec against the code (2026-12-26) and corrected it: a stale reader fails a hash or the root check rather than missing a row (FR-012); raising the start takes the state lock (FR-011); the start is not monotonic today (FR-007); N at least the reorganisation records is necessary and not sufficient (FR-011); before-history is not the only refusal a deep read can get (Edge Cases); SC-005 needs its own harness.
- Not yet reviewed by `forge`, `beacon` or `conduit`: each reviews the slice that reaches its part (plan.md, Slices).
