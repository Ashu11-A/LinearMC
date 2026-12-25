# Documentation requirements

Every document listed in `docs/README.md` meets these requirements.

## 1. Functional requirements

- **FR-1 Readers.** Operators (install, run, monitor, go back), curious
  non-experts (what it is, is it safe) and contributors (build, port, release)
  each find their page in under a minute.
- **FR-2 Order.** Overview, concepts, architecture, configuration, operation,
  reference, FAQ. A page assumes only the README and the concepts page.
- **FR-3 Plain language.** English, active voice, short sentences, the conclusion
  first. Operator pages name files, settings and log lines, not classes. Only
  contributor pages name code.
- **FR-4 Diagrams.** `architecture.md` shows structure and data flow with Mermaid
  diagrams that match the code.
- **FR-5 Honest numbers.** A performance claim says what was measured, on what,
  and what was not measured. A number that no longer holds is removed.
- **FR-6 Settings and log lines.** Every setting has its place, its default and
  what a bad value does. A quoted log line exists in the code, word for word.
- **FR-7 Safety first.** The limits of crash safety, the danger of level 12 and
  above, the backup and the way back appear wherever an operator could go wrong.
- **FR-8 One home per fact.** Other pages link to it. `configuration.md` is the
  home of the defaults.

## 2. Non-functional requirements

- **NFR-1 Verified.** Every claim traces to the current code or to a checked-in
  config or workflow file. A claim that cannot be verified is removed.
- **NFR-2 Links.** Every link and anchor resolves, and every named path exists.
- **NFR-3 Freshness.** Pages describe `core/`, `adapter/` and the three legs as
  they are now. Only the changelog, the release notes and the upgrade guide
  describe older versions.
- **NFR-4 Pending results.** An HTML comment with `TODO(<test>)` marks a result
  that does not exist yet. Only that result removes it.
- **NFR-5 Clean Markdown.** One H1, then H2 and H3. Valid Mermaid. Tables for
  reference data.
- **NFR-6 Review.** Before an operator page is replaced, someone checks each
  setting: name, place in the code, documented value.
- **NFR-7 Scope.** A documentation rewrite changes only `*.md` files.
