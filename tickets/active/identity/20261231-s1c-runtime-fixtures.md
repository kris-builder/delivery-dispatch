# S1C-2: verify employee cutover without changing public IDs

**Baseline:** f3f690377c0002a097edf6f871de99153833e4c3. Merge this test/fixture
commit only with V49 and the employee runtime cutover. It is not deployable alone.

- Current MySQL, browser SQL fixtures and showcase script use unified employee
  storage and structural IDs. Historical standalone migrations still receive
  the old table/column shapes.
- Current queries after StationQueryTests' V1 → V48 → V49 upgrade use the new
  storage. It seeds a pre-V49 pickup receipt with exact old fingerprint and old
  v1 JSON, then replays it through current code without rewriting its worker alias.
- Attendance and receipt tests separate public worker aliases from internal
  employee IDs. Settlement checks physical beneficiary IDs, public fee account
  IDs, and rejection of a foreign alias or an internal ID used as a worker alias.
- For CI: run migration and MySQL/Testcontainers suites and showcase/E2E smoke
  against the integrated version. The browser fixtures and PowerShell parser
  passed syntax checks; Java compile/runtime/DB tests were not run on this
  fixture-only branch. No real data, local Docker, push, or migration execution.
