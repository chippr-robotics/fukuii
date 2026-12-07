import Lake
open Lake DSL

-- The leanSPHINCS modules of ethereum/EthLib at f0e41b61ed6349f7ae35e8a4528c7da847bf27a8, copied
-- verbatim with their transitive imports (no Mathlib), and a stdin/stdout driver.
package «sphincsref» where

lean_lib «EthLib» where
  requiresModuleSystem := true
  globs := #[.submodules `EthLib]

@[default_target]
lean_exe «sphincsref» where
  root := `Main
