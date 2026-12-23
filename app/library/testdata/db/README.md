# v3-release.db

A library database written by the **released v3 code** (release 1, `main` at commit 3e31359), not by
the development schema: the release-1 `Library` scanned five files (two FLAC 16-bit, one FLAC
24/96, one DSF, and a copy of one FLAC at a second path, so two rows share a content hash), ran its
verification, then created a playlist, a favourite and play history through release-1
`Collections`. `LibraryIdentityTest.theReleasedV3DatabaseMigrates` migrates it to v4 on every run.
