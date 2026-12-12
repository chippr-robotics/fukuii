- **EEST Hegota CI gate (B-761, spec 033 T002).** A new informational workflow, `eest-hegota.yml` (check `EEST Hegota`,
  gate `eest-hegota`), fetches the hegota-devnet-0 fixtures, `tests-hegota-devnet@v0.1.0`, pinned by the root hash of
  their release index. It replays the 3,963 Bogotá and Amsterdam→Bogotá blockchain tests through block import, and
  fails on any divergence or on fewer than 3,963 tests. It then puts the 9,527 Bogotá tests whose one block holds one
  frame transaction through the pool and the payload builder, and checks the release's exact counts: 113 built to
  the fixture's block hash and 9,414 refused by pool policy. The fixtures come from a devnet release and are re-pinned
  when a new one is cut.
