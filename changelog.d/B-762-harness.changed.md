- **The execution-spec replay no longer takes any rejection for the expected one (B-762).** For a fixture that
  expects a transaction-level exception, the block must be refused before it is executed. A rejection on gas used or
  the state root, which is what a client missing the rule produces, is now a failure. This is how the two fixes above
  were found. Matching the exception name itself is B-848.
