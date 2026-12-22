# Contributing to Fidelis

Contributions are welcome: bug reports, fixes, tests, documentation and hardware results (see
`docs/hardware-matrix.md`).

Fidelis is **not open source**. Read [LICENSE](LICENSE) before contributing. In short:

- You may fork and change the code **only to propose a contribution** (a pull request or patch).
  You may not reuse, redistribute or publish the code, or release your own builds.
- By submitting a contribution you confirm that you wrote it (or have the right to submit it),
  and you **assign its rights to the project owner** (section 3 of the licence).
- Do not include code copied from other projects. Third-party libraries are added as declared
  dependencies only, and they must be listed in `docs/licenses.md`; CI runs
  `scripts/licence-audit.sh` to check this.

## How to contribute

1. Open an issue describing the bug or the change.
2. Fork the repository, make the change on a branch, and run the checks:
   - `cd app && ./gradlew test :android-app:lintDebug` (JVM tests, Android lint);
   - the native tests: `cmake -S app/android-app/src/main/cpp/test -B build && cmake --build build && ctest --test-dir build`;
   - `cd windows/fidelis-audio && cargo test` if you touched the Windows engine.
3. Open a pull request. Say what you tested, and on which hardware for audio changes. Never
   report a hardware result you did not observe.

By opening a pull request you agree to the contribution terms in the licence.
